package dev.phoneagent.core.model.anthropic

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
import dev.phoneagent.core.ports.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Entry point of the Anthropic Messages adapter (model-layer §3.3). One instance per app: it owns
 * the HTTP client (connection pool) every model it creates shares. The wire format is implemented
 * on OkHttp directly, not with the official Java SDK (ADR 2026-11-01-anthropic-adapter).
 */
public class AnthropicAdapters internal constructor(
    http: OkHttpClient,
    private val credentials: CredentialResolver,
    clock: Clock,
    io: CoroutineDispatcher,
    internal val limits: AnthropicReplyLimits = AnthropicReplyLimits(),
) {
    /**
     * @param credentials turns profile credentials into secrets at request time.
     * @param timeouts HTTP timeouts; validated on construction.
     * @param clock wall clock for HTTP-date `retry-after` values.
     * @param limits how much of a successful reply is read; validated on construction.
     */
    public constructor(
        credentials: CredentialResolver,
        timeouts: AnthropicTimeouts = AnthropicTimeouts(),
        clock: Clock = Clock.System,
        limits: AnthropicReplyLimits = AnthropicReplyLimits(),
    ) : this(timeouts.client(), credentials, clock, Dispatchers.IO, limits)

    internal val env: AnthropicEnv = AnthropicEnv(HttpTransport(http, io, limits), credentials, clock)

    /**
     * The model [model] behind [profile], sending [settings] (the ones saved with the profile;
     * [AnthropicSettings.effectiveFor] fits them to this model first when one profile serves
     * several). [blobs] reads the images of the session it serves. [ChatModel.prepare] gives the
     * snapshot of these inputs as they are now; requests are shaped by their own `wire` snapshot,
     * never by later changes to [profile]. The model keeps its own copy of [capabilities]' level
     * list and verified set, so later edits to the collections given here change neither
     * [ChatModel.prepare] nor [ChatModel.info].
     *
     * Throws [IllegalArgumentException] for a profile of another protocol, and
     * [ModelError.InvalidRequest] naming the setting for [settings] that do not fit the endpoint
     * and the model (a Claude API beta on another endpoint, a server fallback for a model without
     * one): a configuration error, never dropped on the way.
     */
    public fun model(
        profile: ProviderProfile,
        model: ModelId,
        capabilities: ModelCapabilities,
        blobs: BlobSource,
        settings: AnthropicSettings = AnthropicSettings.defaultsFor(profile, model),
    ): ChatModel {
        val info = ModelInfo(profile.id, model, profile.protocol, capabilities)
        return model(profile, info, blobs, settings, env)
    }

    /**
     * The model [info] describes, on [env] instead of this instance's own (a "test and save"
     * run's, [AnthropicProbe]).
     */
    internal fun model(
        profile: ProviderProfile,
        info: ModelInfo,
        blobs: BlobSource,
        settings: AnthropicSettings,
        env: AnthropicEnv,
    ): ChatModel {
        require(profile.protocol == ModelProtocol.ANTHROPIC_MESSAGES) {
            "Provider ${profile.id}: ${profile.protocol} is not Anthropic Messages"
        }
        val capabilities = info.capabilities
        val frozen =
            capabilities.copy(
                reasoningLevels = capabilities.reasoningLevels?.toList(),
                verified = capabilities.verified.toSet(),
            )
        return MessagesModel(profile, info.copy(capabilities = frozen), blobs, env, settings)
    }

    /** "Test and save" for profiles of this adapter, with its HTTP client and credentials. */
    public fun probe(): AnthropicProbe = AnthropicProbe(this)

    /**
     * An env for one "test and save" run: this instance's transport and clock, with its credentials
     * behind a [RecordingCredentials], which keeps every secret the run's requests send.
     */
    internal fun recording(): Pair<AnthropicEnv, RecordingCredentials> {
        val recording = RecordingCredentials(credentials)
        return AnthropicEnv(env.transport, recording, env.clock) to recording
    }
}

/**
 * HTTP timeouts of the adapter, in milliseconds. [readMs] is the longest silence allowed between
 * two bytes of a stream: thinking can run for minutes before the first text.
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
public data class AnthropicTimeouts(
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
     * The adapter's client. Every `complete()` is one HTTP request: the caller retries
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

/** The longest [AnthropicTimeouts.idleConnectionKeepAlive]. */
private val MAX_KEEP_ALIVE = 5.minutes

/** Idle connections a pool that keeps any may hold: OkHttp's default. */
private const val MAX_IDLE_CONNECTIONS = 5

/**
 * How much of a successful reply the adapter reads ([HttpReply.lines]), in bytes. A reply past
 * either limit fails with [ModelError.BadResponse] whose text names the limit and quotes nothing of
 * the reply, and what the attempt streamed is not kept ([ModelError.discardsStreamed]): a cut-off
 * prefix of that size would otherwise be logged once per attempt. Both are checked on construction.
 *
 * @property maxLineBytes the longest line, its terminator not counted: from 64 KiB (a long event of
 *   a normal reply, or a whole JSON reply on one line) to [Int.MAX_VALUE] (a line is read as one
 *   string).
 * @property maxReplyBytes the most body bytes read, at least [maxLineBytes].
 */
public data class AnthropicReplyLimits(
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
    internal fun pastLimit(error: ModelError): AnthropicPastLimit? =
        when (error.message) {
            lineTooLong().message -> AnthropicPastLimit(AnthropicReplyLimit.LINE, maxLineBytes)
            replyTooLong().message -> AnthropicPastLimit(AnthropicReplyLimit.REPLY, maxReplyBytes)
            else -> null
        }
}

/** The two limits of [AnthropicReplyLimits]. */
public enum class AnthropicReplyLimit {
    /** [AnthropicReplyLimits.maxLineBytes]: a line. */
    LINE,

    /** [AnthropicReplyLimits.maxReplyBytes]: the whole reply. */
    REPLY,
}

/**
 * A reply went past [limit] of its [AnthropicReplyLimits], which was [bytes] long
 * ([AnthropicProbeResult.Failed.pastLimit]).
 */
public data class AnthropicPastLimit(
    val limit: AnthropicReplyLimit,
    val bytes: Long,
)

private const val MIN_LINE_BYTES = 64L * 1024
private const val DEFAULT_MAX_LINE_BYTES = 16L * 1024 * 1024
private const val DEFAULT_MAX_REPLY_BYTES = 32L * 1024 * 1024

/** What every model of one [AnthropicAdapters] shares. */
internal class AnthropicEnv(
    val transport: HttpTransport,
    private val credentials: CredentialResolver,
    val clock: Clock,
) {
    /** The secret for [credential]; refuses values HTTP headers cannot carry (without echoing them). */
    suspend fun secret(credential: Credential): String? {
        val secret = credentials.secret(credential, rejected = null)?.value?.trim()
        if (secret != null && secret.any { it < ' ' || it > '~' }) {
            throw ModelError.Auth("the stored credential contains characters an HTTP header cannot carry")
        }
        return secret?.takeIf { it.isNotEmpty() }
    }

    /** The POST of [body] to [url] with the headers [rules] and [betas] call for. */
    fun post(
        url: HttpUrl,
        rules: WireRules,
        betas: List<String>,
        secret: String?,
        body: JsonObject,
    ): Request {
        val builder =
            Request
                .Builder()
                .url(url)
                .headers(rules.headers)
                .header("anthropic-version", rules.apiVersion)
                .header("Accept", "text/event-stream")
        if (betas.isNotEmpty()) builder.header("anthropic-beta", betas.joinToString(","))
        authorize(builder, rules.bearer, secret)
        return builder.post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
    }

    /**
     * The GET of [url] that accepts JSON, with [headers] (checked like a snapshot's:
     * [WireRules.extraHeaders]) and the API version and key [settings] send.
     */
    fun get(
        url: HttpUrl,
        headers: Map<String, String>,
        settings: AnthropicSettings,
        secret: String?,
    ): Request {
        val builder =
            Request
                .Builder()
                .url(url)
                .headers(WireRules.extraHeaders(headers))
                .header("anthropic-version", settings.apiVersion)
                .header("Accept", "application/json")
        authorize(builder, settings.auth == AnthropicAuth.BEARER, secret)
        return builder.get().build()
    }

    /** Puts [secret] into `Authorization: Bearer` when [bearer], else into `x-api-key`; nothing without one. */
    private fun authorize(
        builder: Request.Builder,
        bearer: Boolean,
        secret: String?,
    ) {
        secret ?: return
        if (bearer) builder.header("Authorization", "Bearer $secret") else builder.header("x-api-key", secret)
    }
}

private val JSON_MEDIA_TYPE = "application/json".toMediaType()
