package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialKind
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.RequestSettings
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.ToolDef
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.WireProfile
import dev.phoneagent.core.model.kind
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Test and save" for Anthropic Messages profiles (model-layer §4.1): list the models, then let the
 * candidate model really call a trial tool (a few dozen tokens). The profile passes only when both
 * steps do; the result then carries [VerifiedCapability.TOOL_CALL] and the settings the trial
 * passed with. Nothing is negotiated: the trial sends the settings the model will run with, and a
 * refusal fails the run with the provider's own words. Saving, and the "use the preset" hint (by the
 * address's host), are the app's part.
 *
 * Its results mask every secret a run's requests sent: each run reads the credentials through a
 * [RecordingCredentials] of its own.
 */
public class AnthropicProbe internal constructor(
    private val adapters: AnthropicAdapters,
) {
    /**
     * Runs both steps for [candidate] behind [profile] (an Anthropic Messages profile, else
     * [IllegalArgumentException] before any request). [capabilities] are the preset's or the app's
     * initial values; on success they come back with `tools = true` and
     * [VerifiedCapability.TOOL_CALL]. [token] is what the model must pass to the trial tool (random
     * by default).
     *
     * 1. `GET {baseUrl}/v1/models?limit=1000`, with the API version, key and headers [settings] and
     *    [profile] send. 404, 405 and 501 mean the endpoint has no listing: the trial still checks
     *    the address. Any other failure fails the run at [AnthropicProbeStep.LIST_MODELS].
     * 2. The trial call, with [settings] (the model's snapshot and its server-side context edits),
     *    so it checks the request shape the model's tasks send. Settings that do not fit the
     *    endpoint, the model or its window fail it as [ModelErrorKind.INVALID_REQUEST] before
     *    anything is sent ([AnthropicAdapters.model]).
     *
     * A key the trial request itself contains ([TrialCall.holds]: the model's name, the token, the
     * tool's name and schema, the prompts) fails the run before any request, with
     * [AnthropicProbeFailure.CREDENTIAL_IN_TRIAL]: every correct reply would repeat it and be
     * rejected as an echo. A trial reply rejected as an echo fails with
     * [AnthropicProbeFailure.CREDENTIAL_ECHOED] and the fixed text, unmasked; a trial reply past the
     * adapters' [AnthropicReplyLimits] fails with its own fixed text, unmasked, no reason, and the
     * limit it went past ([AnthropicProbeResult.Failed.pastLimit]).
     *
     * [contextFloor] is the smallest context window the caller runs [candidate] with, or `null` to
     * compare none. A listing that gives the candidate a smaller window fails the run at
     * [AnthropicProbeStep.LIST_MODELS], before the trial and with no request failing
     * ([AnthropicProbeResult.Failed.window]): the provider gives the model no larger window, so a
     * trial would be wasted, and its result would not change that.
     */
    @Suppress("LongParameterList") // What the run checks, then three with defaults: token, settings, floor.
    public suspend fun testAndSave(
        profile: ProviderProfile,
        candidate: ModelId,
        capabilities: ModelCapabilities,
        token: String = "pa-" + UUID.randomUUID().toString().take(TOKEN_LENGTH),
        settings: AnthropicSettings = AnthropicSettings.defaultsFor(profile, candidate),
        contextFloor: Long? = null,
    ): AnthropicProbeResult {
        require(profile.protocol == ModelProtocol.ANTHROPIC_MESSAGES) {
            "Provider ${profile.id}: ${profile.protocol} is not Anthropic Messages"
        }
        val run = Run(profile, candidate, capabilities, token, settings)
        return when (val first = run.firstStep()) {
            is FirstStep.Stopped -> {
                first.result
            }

            is FirstStep.Listed -> {
                belowFloor(first.listing, candidate, contextFloor, run.redactor())
                    ?: run.trial(first.listing)
            }
        }
    }

    /** One "test and save" run; its results mask every secret [recording] handed out. */
    private inner class Run(
        val profile: ProviderProfile,
        val candidate: ModelId,
        val capabilities: ModelCapabilities,
        val token: String,
        val settings: AnthropicSettings,
    ) {
        private val env: AnthropicEnv
        private val recording: RecordingCredentials

        init {
            val (env, recording) = adapters.recording()
            this.env = env
            this.recording = recording
        }

        /** The secret checked against the trial request, then the listing; a failure of either stops the run. */
        suspend fun firstStep(): FirstStep =
            try {
                val secret = env.secret(profile.credential)
                if (secret != null && TrialCall.holds(secret, token, candidate)) {
                    FirstStep.Stopped(IN_TRIAL)
                } else {
                    FirstStep.Listed(listing(secret))
                }
            } catch (e: ModelError) {
                FirstStep.Stopped(
                    AnthropicProbeResult.Failed(AnthropicProbeStep.LIST_MODELS, e.kind, masked(e.message.orEmpty())),
                )
            }

        /**
         * The listing for a request that sends [secret], or `null` without a listing endpoint.
         *
         * The body is read with [HttpReply.maskedText], the reader of error bodies: this transport
         * (a copy of the OpenAI one, kept in step with it) has no other bounded reader of a
         * successful body. It reads at most [LISTING_LIMIT] characters (a longer listing is cut and
         * so is not JSON) and masks every form of this run's secrets before the body is parsed, so
         * an entry whose id holds one shows the mask and is left out ([shows]). A read that fails
         * names the step "reading the error body".
         */
        private suspend fun listing(secret: String?): Listing? {
            val url =
                "${profile.baseUrl}/v1/models"
                    .toHttpUrl()
                    .newBuilder()
                    .addQueryParameter("limit", LISTING_PAGE.toString())
                    .build()
            val redactor = Redactor(recording.known())
            val request = env.get(url, profile.headers, settings, secret)
            val outcome =
                env.transport.send(request, redactor) { reply ->
                    if (reply.successful) {
                        Fetched.Body(reply.maskedText(LISTING_LIMIT))
                    } else {
                        Fetched.Failure(reply.status, reply.headers, reply.maskedText())
                    }
                }
            return when (outcome) {
                is Fetched.Body -> {
                    parseListing(outcome.text)
                }

                is Fetched.Failure -> {
                    if (outcome.status in NO_LISTING) return null
                    throw AnthropicErrors.fromHttp(
                        outcome.status,
                        outcome.headers,
                        outcome.body,
                        env.clock.epochMillis(),
                        redactor,
                    )
                }
            }
        }

        /** The trial call after [listing], and the run's result. */
        suspend fun trial(listing: Listing?): AnthropicProbeResult {
            val reply =
                try {
                    val info = ModelInfo(profile.id, candidate, profile.protocol, capabilities)
                    val model = adapters.model(profile, info, NO_IMAGES, settings, env)
                    model.complete(TrialCall.request(token, model.prepare(null)))
                } catch (e: ModelError) {
                    return failed(e)
                }
            return result(reply, listing)
        }

        /**
         * The trial call failed with [error]. Only the echo of a secret ([CredentialEcho]) is
         * [AnthropicProbeFailure.CREDENTIAL_ECHOED]: a reply past the [AnthropicReplyLimits]
         * discards what it streamed as well, and is a bad response of the provider, not of the key;
         * it names the limit instead ([AnthropicProbeResult.Failed.pastLimit]).
         */
        private fun failed(error: ModelError): AnthropicProbeResult =
            if (error.discardsStreamed) {
                // Fixed text without provider words: masking it would only garble it (a one-letter key).
                AnthropicProbeResult.Failed(
                    AnthropicProbeStep.TOOL_CALL,
                    error.kind,
                    error.message.orEmpty(),
                    AnthropicProbeFailure.CREDENTIAL_ECHOED.takeIf { error.message == ECHOED },
                    pastLimit = adapters.limits.pastLimit(error),
                )
            } else {
                AnthropicProbeResult.Failed(AnthropicProbeStep.TOOL_CALL, error.kind, masked(error.message.orEmpty()))
            }

        /**
         * The outcome of a trial that got [reply]. Every secret the run sent masks it, including
         * ones handed out after the listing: an entry holding one is left out of the models.
         */
        private fun result(
            reply: ChatResponse,
            listing: Listing?,
        ): AnthropicProbeResult {
            val redactor = Redactor(recording.known())
            val problem = checkTrialCall(reply, token)
            val verified =
                capabilities.copy(tools = true, verified = capabilities.verified + VerifiedCapability.TOOL_CALL)
            val shown =
                listing?.let { page -> Listing(page.models.filter { it.id.value.shows(redactor) }, page.more) }
            return problem?.let { (trial, text) ->
                AnthropicProbeResult.Failed(AnthropicProbeStep.TOOL_CALL, null, text, trial = trial)
            }
                ?: AnthropicProbeResult.Passed(shown?.models, verified, shown?.listed(candidate), settings)
        }

        private fun masked(text: String): String = redactor().text(text)

        /** A redactor of every secret this run has handed out so far. */
        fun redactor(): Redactor = Redactor(recording.known())

        private fun parseListing(body: String): Listing {
            val root =
                try {
                    Json.parseToJsonElement(body) as? JsonObject
                } catch (ignoredQuotingParseError: SerializationException) {
                    // Neither its message nor the body is quoted: an escape no parser has read can hide a secret.
                    throw ModelError.BadResponse(
                        "model list is not JSON, or longer than $LISTING_LIMIT characters (${Unquoted.size(body)})",
                    )
                }
            val entries =
                root?.get("data") as? JsonArray ?: throw ModelError.BadResponse("model list has no data array")
            return Listing(
                models = entries.mapNotNull { entry -> (entry as? JsonObject)?.let(::listed) }.distinctBy { it.id },
                more = (root["has_more"] as? JsonPrimitive)?.booleanOrNull == true,
            )
        }
    }

    /** One listing entry, its id as listed; an entry whose id is not a usable model id is skipped. */
    private fun listed(entry: JsonObject): AnthropicListedModel? {
        val id = entry.str("id")?.let(::modelIdOf) ?: return null
        val image = entry.obj("capabilities")?.obj("image_input")?.get("supported") as? JsonPrimitive
        val window = (entry["max_input_tokens"] as? JsonPrimitive)?.takeUnless { it.isString }
        return AnthropicListedModel(
            id = id,
            contextTokens = window?.intOrNull?.takeIf { it > 0 },
            vision = image?.booleanOrNull,
        )
    }

    /** [id] as a model id, or `null` when the provider listed a name no model id can hold. */
    private fun modelIdOf(id: String): ModelId? =
        try {
            ModelId(id)
        } catch (ignoredIllegalRemoteId: IllegalArgumentException) {
            // An illegal remote id (blank, too long, control characters): only its own entry is skipped.
            null
        }

    /**
     * Why [reply] is not the expected trial call, and the same in English, or `null` when it is.
     * Only a reply that finished as a tool step ([StopReason.TOOL_USE]) verifies anything: one cut
     * at the output limit fails even with the right call. It quotes nothing from the reply
     * (model-layer §2): it says what was wrong, and how long the text was.
     */
    private fun checkTrialCall(
        reply: ChatResponse,
        token: String,
    ): Pair<AnthropicTrialProblem, String>? {
        val call = reply.toolCalls.firstOrNull { it.name == TrialCall.TOOL }
        val stop = reply.stopReason
        return when {
            stop != StopReason.TOOL_USE && (call != null || stop != StopReason.END_TURN) -> {
                AnthropicTrialProblem.NotFinished(stop) to
                    "the reply did not finish normally (stop reason $stop), so the trial call is not verified"
            }

            call == null -> {
                val text = reply.parts.filterIsInstance<Part.Text>().sumOf { it.text.length }
                AnthropicTrialProblem.NoToolCall(text) to
                    "the model answered without calling the trial tool, with $text characters of text"
            }

            tokenOf(call.argsJson) == token -> {
                null
            }

            else -> {
                AnthropicTrialProblem.WrongArguments to
                    "the trial tool got arguments that are ${unexpected(call.argsJson)}, not the token it was asked for"
            }
        }
    }

    /** What trial arguments without the right token are, unquoted. */
    private fun unexpected(argsJson: String): String {
        val args =
            try {
                Json.parseToJsonElement(argsJson)
            } catch (ignoredNotJson: SerializationException) {
                // Described by its length only.
                null
            }
        val token = (args as? JsonObject)?.get("token")
        return when {
            args == null -> "not JSON (${Unquoted.size(argsJson)})"
            args !is JsonObject -> Unquoted.shape(args)
            token == null -> "an object without a token"
            else -> "an object whose token is ${Unquoted.shape(token)}"
        }
    }

    /** The trial call's `token` argument, or `null` when the arguments are not an object holding one. */
    private fun tokenOf(argsJson: String): String? {
        val args =
            try {
                Json.parseToJsonElement(argsJson) as? JsonObject
            } catch (ignoredNotJson: SerializationException) {
                // Reported by the caller, which describes the text without quoting it.
                null
            }
        return (args?.get("token") as? JsonPrimitive)?.contentOrNull?.trim()
    }

    private companion object {
        const val TOKEN_LENGTH = 8
        const val LISTING_LIMIT = 8 * 1024 * 1024

        /** The largest page `GET /v1/models` gives (its `limit` is 1 to 1000). */
        const val LISTING_PAGE = 1000
    }
}

/**
 * Whether a listed id may be shown: it holds no credential [redactor] masks and no mask the
 * listing's read already put in place of one ([HttpReply.maskedText]). An id is never shown
 * rewritten.
 */
private fun String.shows(redactor: Redactor): Boolean = Redactor.MASK !in this && redactor.text(this) == this

/** Statuses of an endpoint without a listing: the trial goes on without one. */
private val NO_LISTING = setOf(Status.NOT_FOUND, 405, 501)

/** The message of the trial's failure when the reply echoed a secret ([CredentialEcho.error]). */
private val ECHOED: String? = CredentialEcho.error().message

/** What the listing request got, read before the response is closed. */
private sealed interface Fetched {
    class Body(
        val text: String,
    ) : Fetched

    class Failure(
        val status: Int,
        val headers: Headers,
        val body: String,
    ) : Fetched
}

/** Where "test and save" stopped before the trial call, or the listing it goes on with. */
private sealed interface FirstStep {
    class Listed(
        val listing: Listing?,
    ) : FirstStep

    class Stopped(
        val result: AnthropicProbeResult.Failed,
    ) : FirstStep
}

/**
 * The failure of a run whose [listing] gives [candidate] a context window below [floor]; `null`
 * without a floor, a listing, the candidate on its page or a window for it. A number whose decimal
 * text holds a secret of the run (what [redactor] masks) is left out, of the window and of the
 * message: the listing is masked before it is read, but a window written another way (`1e5`) is not.
 */
private fun belowFloor(
    listing: Listing?,
    candidate: ModelId,
    floor: Long?,
    redactor: Redactor,
): AnthropicProbeResult.Failed? {
    val listed = listing?.models?.firstOrNull { it.id == candidate }?.contextTokens
    return if (listed != null && floor != null && listed < floor) {
        val window = AnthropicWindowBelowFloor(candidate, listed.unlessMasked(redactor), floor.unlessMasked(redactor))
        AnthropicProbeResult.Failed(
            AnthropicProbeStep.LIST_MODELS,
            null,
            if (window.listed != null && window.floor != null) {
                "the listing gives $candidate a context window of $listed; it needs at least $floor"
            } else {
                "the listing gives $candidate a context window below the smallest it is run with"
            },
            window = window,
        )
    } else {
        null
    }
}

/** This number, or `null` when its decimal text holds a secret [redactor] masks (a key of digits). */
private fun <T : Number> T.unlessMasked(redactor: Redactor): T? =
    takeIf { redactor.text(it.toString()) == it.toString() }

/**
 * A listing page: [models] are its usable entries, one per id, and [more] is its `has_more`. As
 * parsed it holds every id as read; a result only gets the page of the entries that [shows], and
 * only those list the candidate, so an id that holds a secret never counts, whatever escape
 * carried it past the masking of the read.
 */
private class Listing(
    val models: List<AnthropicListedModel>,
    val more: Boolean,
) {
    /** Whether [candidate] is listed: `null` (not known) when it is not on this page and there are more. */
    fun listed(candidate: ModelId): Boolean? =
        when {
            models.any { it.id == candidate } -> true
            more -> null
            else -> false
        }
}

private val IN_TRIAL =
    AnthropicProbeResult.Failed(
        AnthropicProbeStep.TOOL_CALL,
        null,
        "the API key is part of the trial request's own text, so every correct reply would repeat it and be " +
            "rejected; use another key, or choose no key if this service needs none",
        AnthropicProbeFailure.CREDENTIAL_IN_TRIAL,
    )

/**
 * The trial call of "test and save": the request and what a correct reply repeats of it. A copy of
 * the OpenAI probe's (capabilities may not share code); keep the two in step.
 */
private object TrialCall {
    const val TOOL = "confirm_connection"

    /** The trial request asking for [token], sent with [settings] (the probed model's, for no reasoning level). */
    fun request(
        token: String,
        settings: RequestSettings,
    ): ChatRequest = request(token, settings.wire).copy(contextEdits = settings.contextEdits)

    private fun request(
        token: String,
        wire: WireProfile,
    ): ChatRequest =
        ChatRequest(
            system = listOf(PromptBlock("probe", "You are a connection check. Do what the user asks, using the tool.")),
            tools = listOf(ToolDef(TOOL, "Confirms that the connection works.", TRIAL_SCHEMA)),
            messages = listOf(Message(Role.USER, listOf(Part.Text("Call $TOOL with token \"$token\".")))),
            wire = wire,
            cache = CacheLayout.NONE,
        )

    /**
     * Whether [secret] is part of the trial's own content: [model]'s name (sent as is, and repeated
     * by the reply), the prompts, the tool's name, description and schema, and the arguments a
     * correct reply sends (`{"token":"<token>"}`). Anywhere in a text counts, not only all of it.
     */
    fun holds(
        secret: String,
        token: String,
        model: ModelId,
    ): Boolean {
        val request = request(token, CONTENT_ONLY)
        val texts =
            request.system.map { it.text } +
                request.tools.flatMap { listOf(it.name, it.description, it.parameters.toString()) } +
                request.messages.flatMap { message -> message.parts.filterIsInstance<Part.Text>().map { it.text } } +
                buildJsonObject { put("token", token) }.toString() +
                model.value
        return texts.any { secret in it }
    }
}

/** A snapshot for reading the trial's content only; never sent. */
private val CONTENT_ONLY = WireProfile(AnthropicWire.MAPPING_VERSION, CredentialKind.NONE)

private val TRIAL_SCHEMA: JsonObject =
    buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("token") {
                put("type", "string")
                put("description", "The token the user gave.")
            }
        }
        putJsonArray("required") { add("token") }
        put("additionalProperties", false)
    }

/** Blobs of the trial request, which has none: any read fails. */
internal val NO_IMAGES: BlobSource = BlobSource { ref -> throw IOException("probe requests carry no images ($ref)") }

/**
 * A resolver that hands out [credentials]' secrets unchanged and keeps each one as sent (trimmed),
 * for masking what one "test and save" run shows. A refused value goes on to [credentials] as is.
 */
internal class RecordingCredentials(
    private val credentials: CredentialResolver,
) : CredentialResolver {
    private val handedOut = CopyOnWriteArrayList<String>()

    /** The secrets handed out so far. */
    fun known(): List<String> = handedOut.toList()

    override suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue? =
        credentials.secret(credential, rejected).also { secret ->
            secret
                ?.value
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { handedOut += it }
        }

    override suspend fun refused(
        credential: Credential,
        value: SecretValue,
    ): Unit = credentials.refused(credential, value)
}

/**
 * A model from `GET /v1/models`. Capability fields are `null` when the listing does not say.
 *
 * @property id the wire model name.
 * @property contextTokens `max_input_tokens`, or `null` when it is missing, not a JSON number or not
 *   positive.
 * @property vision `capabilities.image_input.supported`, or `null`.
 */
public data class AnthropicListedModel(
    val id: ModelId,
    val contextTokens: Int? = null,
    val vision: Boolean? = null,
)

/** Which "test and save" step failed. */
public enum class AnthropicProbeStep {
    /** `GET /v1/models`. */
    LIST_MODELS,

    /** The trial tool call. */
    TOOL_CALL,
}

/** Outcome of [AnthropicProbe.testAndSave]. */
public sealed interface AnthropicProbeResult {
    /**
     * Both steps passed.
     *
     * @property models the listing's first page, or `null` when the endpoint has none.
     * @property capabilities the input capabilities with the verified tool call.
     * @property candidateListed whether the listing contains the candidate; `null` without a
     *   listing, or when the candidate is not on its first page and there are more.
     * @property settings the settings the trial passed with: what the model's tasks send.
     */
    public data class Passed(
        val models: List<AnthropicListedModel>?,
        val capabilities: ModelCapabilities,
        val candidateListed: Boolean?,
        val settings: AnthropicSettings,
    ) : AnthropicProbeResult

    /**
     * A step failed.
     *
     * @property step which one.
     * @property kind the classified error, or `null` when no request failed (the model answered but
     *   not with the trial call, or the run stopped before the trial).
     * @property message what went wrong, with the provider's own words when it sent any.
     * @property reason why the key made it fail, for the UI to say so without reading [message];
     *   `null` for every other failure.
     * @property trial what was wrong with a trial reply that came back (no [kind], no [reason]), for
     *   the UI to say so in its own words: [message] says the same in English. `null` otherwise.
     * @property pastLimit the limit of the adapters' [AnthropicReplyLimits] the trial reply went
     *   past, for the UI to say so without reading [message]; `null` for every other failure.
     * @property window the listing's window for the candidate when it is below the caller's floor
     *   (no [kind], [message] says the same in English); `null` for every other failure.
     */
    public data class Failed(
        val step: AnthropicProbeStep,
        val kind: ModelErrorKind?,
        val message: String,
        val reason: AnthropicProbeFailure? = null,
        val trial: AnthropicTrialProblem? = null,
        val pastLimit: AnthropicPastLimit? = null,
        val window: AnthropicWindowBelowFloor? = null,
    ) : AnthropicProbeResult
}

/**
 * The listing gives [model] a context window ([listed]) below the smallest the caller runs it with
 * ([floor], the `contextFloor` of [AnthropicProbe.testAndSave]): the run stopped before the trial.
 * Either number is `null` when its decimal text holds a secret the run sent (a key of digits).
 */
public data class AnthropicWindowBelowFloor(
    val model: ModelId,
    val listed: Int?,
    val floor: Long?,
)

/** What was wrong with a trial reply that came back ([AnthropicProbeResult.Failed.trial]). */
public sealed interface AnthropicTrialProblem {
    /** The reply ended for [stop], not as the trial's tool call, so the call is not verified. */
    public data class NotFinished(
        val stop: StopReason,
    ) : AnthropicTrialProblem

    /** The model answered with [textChars] characters of text and did not call the trial tool. */
    public data class NoToolCall(
        val textChars: Int,
    ) : AnthropicTrialProblem

    /** The trial tool got arguments without the token it was asked for. */
    public data object WrongArguments : AnthropicTrialProblem
}

/**
 * Why the key failed "test and save" ([AnthropicProbeResult.Failed.reason]). Keys are matched
 * exactly, however short (model-layer §2); for both, the UI suggests another key, or no key
 * (`Credential.None`) for a service that needs none.
 */
public enum class AnthropicProbeFailure {
    /** The trial reply held the key the trial sent and was rejected. */
    CREDENTIAL_ECHOED,

    /** The key is part of the trial request's own text, so no request was sent. */
    CREDENTIAL_IN_TRIAL,
}
