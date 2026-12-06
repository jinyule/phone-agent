package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.ports.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Entry point of the OpenAI-style adapters (Chat Completions and Responses, model-layer §2–§4).
 * One instance per app: it owns the HTTP client (connection pool, idle connections kept for
 * [HttpTimeouts.idleConnectionKeepAlive]) that every model it creates shares. OkHttp stays an
 * implementation detail of `:core`.
 */
@Suppress("LongParameterList") // The parts tests replace one by one; production passes only the first five.
public class OpenAiAdapters internal constructor(
    http: OkHttpClient,
    credentials: CredentialResolver,
    clock: Clock,
    io: CoroutineDispatcher,
    newCallId: () -> String,
    /** How much of a successful reply is read. */
    internal val limits: ReplyLimits = ReplyLimits(),
    planRoute: PlanRoute = PRODUCTION_PLAN_ROUTE,
) {
    /**
     * @param credentials turns profile credentials into secrets at request time.
     * @param timeouts HTTP timeouts; validated on construction.
     * @param clock wall clock for HTTP-date `retry-after` values.
     * @param limits how much of a successful reply is read; validated on construction.
     */
    public constructor(
        credentials: CredentialResolver,
        timeouts: HttpTimeouts = HttpTimeouts(),
        clock: Clock = Clock.System,
        limits: ReplyLimits = ReplyLimits(),
    ) : this(timeouts.client(), credentials, clock, Dispatchers.IO, ::randomCallId, limits)

    internal val env: AdapterEnv = AdapterEnv(HttpTransport(http, io, limits), credentials, clock, newCallId, planRoute)

    /**
     * The model [model] behind [profile]. [blobs] reads the images of the session it serves (blobs
     * are stored per session, so create one model per session or pass a session-aware source).
     * [wire] is the request shape "test and save" saved with the profile
     * ([ProbeResult.Passed.wire]); a route never probed passes [WireOptions.defaultsFor] explicitly.
     * There is no default, so a saved negotiation cannot be dropped by omission; the model never
     * changes it. Throws [IllegalArgumentException] for
     * profiles the OpenAI adapters cannot serve (another protocol), and for [wire] that recovers
     * leaked calls in a format the route does not allow ([WireOptions.allowedLeakedCalls]).
     */
    public fun model(
        profile: ProviderProfile,
        model: ModelId,
        capabilities: ModelCapabilities,
        blobs: BlobSource,
        wire: WireOptions,
    ): ChatModel = model(profile, ModelInfo(profile.id, model, profile.protocol, capabilities), blobs, wire, env)

    /**
     * The model [info] describes, on [env] (the probe's is [AdapterEnv.recording]). It keeps its
     * own copy of the capabilities' collections, so a later change of the caller's reaches
     * neither its [ChatModel.info] nor what it prepares.
     */
    internal fun model(
        profile: ProviderProfile,
        info: ModelInfo,
        blobs: BlobSource,
        wire: WireOptions,
        env: AdapterEnv,
    ): ChatModel {
        val own = info.copy(capabilities = info.capabilities.copied())
        return when (profile.protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS -> {
                ChatCompletionsModel(profile, own, wire, blobs, env)
            }

            ModelProtocol.OPENAI_RESPONSES -> {
                ResponsesModel(profile, own, wire, blobs, env)
            }

            // EXTERNAL never gets here (ProviderProfile refuses it); it shares the refusal.
            ModelProtocol.ANTHROPIC_MESSAGES, ModelProtocol.EXTERNAL -> {
                throw IllegalArgumentException("Provider ${profile.id}: ${profile.protocol} is not an OpenAI protocol")
            }
        }
    }

    /** "Test and save" for profiles of these protocols (model-layer §4.1). */
    public fun probe(): ProviderProbe = ProviderProbe(this)
}

/** These capabilities with copies of their collections, which the caller may still change. */
private fun ModelCapabilities.copied(): ModelCapabilities =
    copy(reasoningLevels = reasoningLevels?.toList(), verified = verified.toSet())

/**
 * HTTP timeouts of the adapters, in milliseconds, and how long an idle connection is kept.
 * [readMs] is the longest silence allowed between two bytes of a stream: reasoning models can
 * think for minutes without sending anything. All are checked on construction.
 *
 * @property connectMs TCP and TLS connect, > 0.
 * @property readMs idle time between received bytes, > 0.
 * @property writeMs idle time while sending the request (large screenshots), > 0.
 * @property idleConnectionKeepAlive how long a connection stays in the pool between requests for
 *   reuse, from zero (the default: no connection is reused) to five minutes. A server can close an
 *   idle connection without saying so, and the next request on it then fails (OkHttp's resend is
 *   off, model-layer §3.1); raise it only for a server whose own idle timeout is known to be
 *   longer.
 */
public data class HttpTimeouts(
    val connectMs: Long = 15_000,
    val readMs: Long = 300_000,
    val writeMs: Long = 60_000,
    val idleConnectionKeepAlive: Duration = Duration.ZERO,
) {
    init {
        require(connectMs > 0 && readMs > 0 && writeMs > 0) { "HTTP timeouts must be > 0 ms: $this" }
        require(idleConnectionKeepAlive >= Duration.ZERO && idleConnectionKeepAlive <= MAX_KEEP_ALIVE) {
            "idleConnectionKeepAlive must be between 0 and $MAX_KEEP_ALIVE: $idleConnectionKeepAlive"
        }
    }

    /**
     * The adapters' client. Every `complete()` attempt is one HTTP request: the caller retries
     * (`requestError`) and logs each attempt, so OkHttp's own resends are off — connection-failure
     * retries, redirects (a 307/308 would resend the POST) and the 503 `Retry-After: 0` follow-up
     * ([RetryAfterStash]). Its pool keeps idle connections for [idleConnectionKeepAlive].
     */
    internal fun client(): OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .writeTimeout(writeMs, TimeUnit.MILLISECONDS)
            .connectionPool(pool())
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor(RetryAfterStash)
            .build()

    /** OkHttp needs a positive keep-alive, so "none" is a pool that keeps no idle connection. */
    private fun pool(): ConnectionPool =
        if (idleConnectionKeepAlive == Duration.ZERO) {
            ConnectionPool(0, 1, TimeUnit.NANOSECONDS)
        } else {
            ConnectionPool(MAX_IDLE_CONNECTIONS, idleConnectionKeepAlive.inWholeNanoseconds, TimeUnit.NANOSECONDS)
        }
}

private val MAX_KEEP_ALIVE: Duration = 5.minutes

/**
 * How much of a successful reply the adapters read ([HttpReply.lines]), in bytes. A reply past
 * either limit fails with [ModelError.BadResponse] whose text names the limit and quotes nothing of
 * the reply, and what the attempt streamed is not kept ([ModelError.discardsStreamed]): a cut-off
 * prefix of that size would otherwise be logged once per attempt. Both are checked on construction.
 *
 * @property maxLineBytes the longest line, its terminator not counted: from 64 KiB (a long event of
 *   a normal reply: `response.completed` holds the whole response) to [Int.MAX_VALUE] (a line is
 *   read as one string).
 * @property maxReplyBytes the most body bytes read, at least [maxLineBytes].
 */
public data class ReplyLimits(
    val maxLineBytes: Long = DEFAULT_MAX_LINE_BYTES,
    val maxReplyBytes: Long = DEFAULT_MAX_REPLY_BYTES,
) {
    init {
        require(maxLineBytes >= MIN_LINE_BYTES && maxLineBytes <= Int.MAX_VALUE) {
            "maxLineBytes must be between $MIN_LINE_BYTES and ${Int.MAX_VALUE}: $maxLineBytes"
        }
        require(maxReplyBytes >= maxLineBytes) { "maxReplyBytes must be at least maxLineBytes: $this" }
    }

    /** What a reply with a line longer than [maxLineBytes] fails with: fixed text, nothing of the reply. */
    internal fun lineTooLong(): ModelError.BadResponse =
        ModelError.BadResponse("a line of the reply is longer than $maxLineBytes bytes", discardsStreamed = true)

    /** What a reply longer than [maxReplyBytes] fails with: fixed text, nothing of the reply. */
    internal fun replyTooLong(): ModelError.BadResponse =
        ModelError.BadResponse("the reply is longer than $maxReplyBytes bytes", discardsStreamed = true)

    /** The limit [error] says a reply went past ([lineTooLong], [replyTooLong]), or `null`. */
    internal fun pastLimit(error: ModelError): PastLimit? =
        when (error.message) {
            lineTooLong().message -> PastLimit(ReplyLimit.LINE, maxLineBytes)
            replyTooLong().message -> PastLimit(ReplyLimit.REPLY, maxReplyBytes)
            else -> null
        }
}

/** The two limits of [ReplyLimits]. */
public enum class ReplyLimit {
    /** [ReplyLimits.maxLineBytes]: a line. */
    LINE,

    /** [ReplyLimits.maxReplyBytes]: the whole reply. */
    REPLY,
}

/**
 * A reply went past [limit] of its [ReplyLimits], which was [bytes] long
 * ([ProbeResult.Failed.pastLimit]).
 */
public data class PastLimit(
    val limit: ReplyLimit,
    val bytes: Long,
)

private const val MIN_LINE_BYTES = 64L * 1024
private const val DEFAULT_MAX_LINE_BYTES = 16L * 1024 * 1024
private const val DEFAULT_MAX_REPLY_BYTES = 32L * 1024 * 1024

/** OkHttp's default. */
private const val MAX_IDLE_CONNECTIONS = 5

/**
 * What every adapter instance shares. A [recording] env (one per "test and save" run) also keeps
 * every secret it hands out, so that each later request of the run masks them all from the start,
 * and the HTTP status behind each error it builds.
 */
internal class AdapterEnv(
    val transport: HttpTransport,
    private val credentials: CredentialResolver,
    val clock: Clock,
    val newCallId: () -> String,
    val planRoute: PlanRoute,
    private val record: Record? = null,
) {
    /** What a [recording] env saw. */
    class Record {
        val secrets: MutableList<String> = CopyOnWriteArrayList()

        /** By identity: [ModelError] keeps `Throwable`'s equality. */
        val statuses: MutableMap<ModelError, Int> = ConcurrentHashMap()
    }

    /** A copy of this env that records the secrets it hands out ([known]) and its errors' statuses ([statusOf]). */
    fun recording(): AdapterEnv = AdapterEnv(transport, credentials, clock, newCallId, planRoute, Record())

    /** The secrets a [recording] env has handed out so far, as sent ([secret]); none for any other env. */
    fun known(): List<String> = record?.secrets.orEmpty().toList()

    /**
     * The HTTP status of the failure a [recording] env made [error] from ([AdapterEnv.error],
     * [afterPlanFailure]); `null` for any other error (a stream's error event, the adapter's own
     * checks) or env.
     */
    fun statusOf(error: ModelError): Int? = record?.statuses?.get(error)

    /**
     * The redactor of a request that sends [secret]: it masks the [known] secrets as well, so every
     * cut of the request's error text comes after masking with all of them.
     */
    fun redactor(secret: SecretValue?): Redactor = Redactor(known() + listOfNotNull(secret?.value))

    /**
     * The secret for [credential], as the request sends it; [rejected] is the value a 401 just
     * refused, as this returned it ([CredentialResolver]). Values HTTP headers cannot carry are
     * refused without being echoed.
     *
     * A ChatGPT plan's token is sent exactly as the resolver handed it out, so what goes back as
     * [rejected] is byte for byte what the resolver handed out: a token that is empty or holds
     * anything but printable ASCII without spaces fails as [ModelError.SignInExpired] instead of
     * being changed, and so does no token at all (`null`): a plan request is never sent without
     * one. Any other secret is sent without surrounding whitespace, and an empty one sends no
     * `Authorization` header.
     */
    suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue? =
        sendable(credential, credentials.secret(credential, rejected))
            ?: if (credential is Credential.ChatGptPlan) throw ModelError.SignInExpired() else null

    /**
     * What the resolver [handed] out for [credential], as the request sends it ([secret]), and
     * recorded ([known]); `null` for nothing to send: no value, an empty one, or a ChatGPT plan
     * token that would have to be changed.
     */
    private fun sendable(
        credential: Credential,
        handed: SecretValue?,
    ): SecretValue? {
        if (handed == null) return null
        val secret =
            if (credential is Credential.ChatGptPlan) {
                handed.takeIf { it.value.none { c -> c <= ' ' || c > '~' } }
            } else {
                val trimmed = handed.value.trim()
                if (trimmed.any { it < ' ' || it > '~' }) {
                    throw ModelError.Auth("the stored credential contains characters an HTTP header cannot carry")
                }
                SecretValue(trimmed)
            }
        return secret?.takeIf { it.value.isNotEmpty() }?.also { record?.secrets?.add(it.value) }
    }

    /**
     * What a ChatGPT plan request does after the HTTP [failure] of a request that sent [sent], as
     * [PlanErrors.fromHttp] classifies it ([redactor] masks what the body echoes): the fresh token
     * to send once more, when the failure is worth one ([PlanFailure.renewsToken]) and [renewed]
     * says this request has not had one yet; else the failure's error is thrown.
     *
     * The token is refused for good ([CredentialResolver.refused], told once, with [sent]) when the
     * failure is worth a fresh token but the request already had one, and when the renewal hands
     * back no token the request can send: nothing, [sent] itself, or a value [secret] refuses to
     * send (empty, or one it would have to change). Then nothing more is sent and the request ends
     * as [ModelError.SignInExpired] with the refused request's diagnostic; the value the renewal
     * handed back is not passed on. A [ModelError] the renewal throws ends the request as it is,
     * with that diagnostic added when it has none of its own, so the user can still report the
     * reply that caused it; the resolver is not told the token is refused.
     */
    suspend fun afterPlanFailure(
        credential: Credential,
        sent: SecretValue?,
        failure: HttpFailure,
        redactor: Redactor,
        renewed: Boolean,
    ): SecretValue {
        val classified = PlanErrors.fromHttp(failure, clock.epochMillis(), redactor)
        record?.statuses?.put(classified.error, failure.status)
        if (!classified.renewsToken) throw classified.error
        if (renewed) credentials.endRefused(credential, sent, classified.error)
        val handed =
            try {
                credentials.secret(credential, rejected = sent)
            } catch (renewal: ModelError) {
                // The renewal ends the request: what the refused reply said is all there is to report.
                renewal.diagnostic = renewal.diagnostic ?: classified.error.diagnostic
                throw renewal
            }
        val fresh = sendable(credential, handed)
        if (fresh == null || fresh == sent) {
            val expired = ModelError.SignInExpired().also { it.diagnostic = classified.error.diagnostic }
            credentials.endRefused(credential, sent, expired)
        }
        return fresh
    }

    /** A JSON POST to [url] with the profile's [headers] and a bearer [secret]. */
    fun post(
        url: HttpUrl,
        headers: Headers,
        secret: SecretValue?,
        body: JsonObject,
    ): Request = builder(url, headers, secret).post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()

    /** A GET to [url] with the profile's [headers] and a bearer [secret]. */
    fun get(
        url: HttpUrl,
        headers: Headers,
        secret: SecretValue?,
    ): Request = builder(url, headers, secret).header("Accept", "application/json").get().build()

    private fun builder(
        url: HttpUrl,
        headers: Headers,
        secret: SecretValue?,
    ): Request.Builder {
        val builder = Request.Builder().url(url).headers(headers)
        secret?.let { builder.header("Authorization", "Bearer ${it.value}") }
        return builder.header("Accept", "text/event-stream")
    }

    /**
     * The [ModelError] for the HTTP failure of a request that is not a ChatGPT plan's (a plan
     * request goes through [afterPlanFailure]); [redactor] masks what the body echoes.
     */
    fun error(
        failure: HttpFailure,
        redactor: Redactor,
    ): ModelError =
        ProviderErrors
            .fromHttp(
                failure,
                clock.epochMillis(),
                redactor,
            ).also { record?.statuses?.put(it, failure.status) }
}

/**
 * Tells this resolver that [sent] is refused for good ([CredentialResolver.refused]), then ends the
 * request with [error].
 */
private suspend fun CredentialResolver.endRefused(
    credential: Credential,
    sent: SecretValue?,
    error: ModelError,
): Nothing {
    sent?.let { refused(credential, it) }
    throw error
}

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

/** A non-2xx answer: status, headers and (truncated, redacted) body. */
internal class HttpFailure(
    val status: Int,
    val headers: Headers,
    val body: String,
)

/** Result of one HTTP exchange of a model call. */
internal sealed interface Exchange<out T> {
    /** 2xx, read to the end. */
    class Done<T>(
        val value: T,
    ) : Exchange<T>

    /** Non-2xx. */
    class Failed(
        val failure: HttpFailure,
    ) : Exchange<Nothing>
}

/**
 * Sends [request]; reads a 2xx body with [read], or returns the failure with its body masked by
 * [redactor] (which holds every secret the call has sent so far).
 */
internal suspend fun <T> AdapterEnv.exchange(
    request: Request,
    redactor: Redactor,
    read: suspend (HttpReply) -> T,
): Exchange<T> =
    transport.send(request, redactor) { reply ->
        if (reply.successful) {
            Exchange.Done(read(reply))
        } else {
            Exchange.Failed(HttpFailure(reply.status, reply.headers, reply.maskedText()))
        }
    }

/**
 * The profile's extra headers. [ProviderProfile] already refuses values HTTP cannot carry; should
 * OkHttp still refuse one, the [IllegalArgumentException] names the provider, not the value.
 */
internal fun ProviderProfile.httpHeaders(): Headers =
    try {
        headers.toHeaders()
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("Provider $id: a header value is not valid HTTP", e)
    }

private fun randomCallId(): String = "call_" + UUID.randomUUID().toString().replace("-", "")
