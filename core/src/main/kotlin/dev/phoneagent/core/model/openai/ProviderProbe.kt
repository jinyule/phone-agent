package dev.phoneagent.core.model.openai

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.CacheLayout
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.CredentialKind
import dev.phoneagent.core.model.ErrorDiagnostic
import dev.phoneagent.core.model.Message
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.PromptBlock
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.Role
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.ToolDef
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.WireProfile
import dev.phoneagent.core.model.openai.WireSupport.array
import dev.phoneagent.core.model.openai.WireSupport.int
import dev.phoneagent.core.model.openai.WireSupport.obj
import dev.phoneagent.core.model.openai.WireSupport.str
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * "Test and save" for OpenAI-style providers (model-layer §4.1): list the models, then let the
 * candidate main model really call a trial tool (a few dozen tokens). The profile passes only when
 * both steps do; the result then carries [VerifiedCapability.TOOL_CALL] and the [WireOptions] the
 * trial passed with. This is the only place where request options are negotiated: models never
 * change their options at run time. Failures keep the provider's own words for the user. Saving
 * and the "use the preset" hint ([ProviderPresets.matchingOfficial]) are the app's part.
 */
public class ProviderProbe internal constructor(
    private val adapters: OpenAiAdapters,
) {
    /**
     * `GET {baseUrl}/models`. `null` when the provider has no listing endpoint (404/405/501); the
     * tool call step still checks the address. Throws [ModelError] for every other failure; the
     * address and header values were checked when [profile] was built, with the HTTP client's rules.
     *
     * With ChatGPT plan sign-in the listing is the signed-in account's catalog (Sign in with
     * ChatGPT, "Models and inference"): the `models` array only, each entry by its `slug` only, and
     * only entries whose `visibility` is the string `"list"` (one without it is not shown); a
     * missing `models` array is [ModelError.BadResponse], and every failure, 404/405/501 included,
     * maps as a plan error (the catalog is part of the plan's API, never absent). A 401 that
     * classifies as a refused token gets one fresh token and a second request, as in [ResponsesModel].
     * The plan's listing goes to the plan route only ([PlanRoute]): a profile naming another base
     * URL fails with [ModelError.InvalidRequest] before the token is fetched.
     */
    public suspend fun listModels(profile: ProviderProfile): List<ListedModel>? {
        val env = adapters.env
        val plan = env.planRoute.checkedPlan(profile)
        return listing(profile, env, plan, env.secret(profile.credential, rejected = null))?.models
    }

    /** The listing [profile] gives for a request that sends [secret]; [plan]: see [listModels]. */
    private suspend fun listing(
        profile: ProviderProfile,
        env: AdapterEnv,
        plan: Boolean,
        secret: SecretValue?,
    ): Listing? {
        val url = if (plan) env.planRoute.models else "${profile.baseUrl}/models".toHttpUrl()
        val headers = if (plan) env.planRoute.headers else profile.httpHeaders()
        var sent = secret
        // Every secret sent so far: after a refresh the rejected token may still be echoed.
        var redactor = env.redactor(sent)
        var refreshed = false
        while (true) {
            val exchange = env.exchange(env.get(url, headers, sent), redactor) { it.text(LISTING_LIMIT) }
            if (exchange is Exchange.Done) return parseListing(exchange.value, redactor, plan)
            val failure = (exchange as Exchange.Failed).failure
            if (failure.status in NO_LISTING && !plan) return null
            if (!plan) throw env.error(failure, plan = false, redactor)
            // Classified first: only a refused token is worth a fresh one, and only once.
            val classified = env.planError(failure, redactor)
            if (refreshed || !classified.renewsToken) throw classified.error
            refreshed = true
            sent = env.secret(profile.credential, rejected = sent)
            redactor = redactor.with(sent?.value)
        }
    }

    /**
     * Runs both steps for [candidate]. [capabilities] are the preset's or the listing's initial
     * values; on success they come back with `tools = true` and [VerifiedCapability.TOOL_CALL].
     * [token] is what the model must pass to the trial tool (random by default).
     *
     * [wire] is the request shape to start from. When the provider refuses the trial with HTTP 400
     * or 422 over an optional field the adapters send — `parallel_tool_calls`, `stream_options`,
     * Responses `include` — the trial runs again without it, each field at most once;
     * [ProbeResult.Passed.wire] is the shape that passed, for the app to save with the profile. A
     * field counts as refused when the error's structured `param` names it or, without a `param`,
     * when the provider's message names one of the Chat fields. Nothing else refuses a field: not
     * another status, and not the adapters' own words (a redirect's target names no refusal, so a
     * 3xx fails the trial at once). A field turned off for a trial that then fails anyway is not
     * reported. Throws [IllegalArgumentException], before any request, when [wire] recovers leaked
     * calls in a format the route does not allow ([WireOptions.allowedLeakedCalls]).
     *
     * A key the trial request itself contains ([TrialCall.holds]: the model's name, the token, the
     * tool's name and schema, the prompts) fails the run before any request, with
     * [ProbeFailureReason.CREDENTIAL_IN_TRIAL]: every correct reply would repeat it and be
     * rejected as an echo. A trial reply rejected as an echo fails with
     * [ProbeFailureReason.CREDENTIAL_ECHOED] and the fixed text, unmasked; a trial reply past the
     * adapters' [ReplyLimits] fails with the limit it went past ([ProbeResult.Failed.pastLimit])
     * and the fixed text, unmasked. With ChatGPT plan sign-in, a candidate the plan's catalog does
     * not show fails before the trial request, with [ProbeFailureReason.NOT_IN_CATALOG].
     *
     * [contextFloor] is the smallest context window the caller runs [candidate] with, or `null` to
     * compare none. A listing that gives the candidate a smaller window fails the run at
     * [ProbeStep.LIST_MODELS], before the trial and with no request failing
     * ([ProbeResult.Failed.window]): the provider gives the model no larger window, so a trial
     * would be wasted, and its result would not change that.
     */
    @Suppress("LongParameterList") // What the run checks, then three with defaults: token, options, floor.
    public suspend fun testAndSave(
        profile: ProviderProfile,
        candidate: ModelId,
        capabilities: ModelCapabilities,
        token: String = "pa-" + UUID.randomUUID().toString().take(TOKEN_LENGTH),
        wire: WireOptions = WireOptions.defaultsFor(profile),
        contextFloor: Long? = null,
    ): ProbeResult {
        wire.requireFits(profile)
        // Records every secret this run's requests use: what the results must not show.
        val env = adapters.env.recording()
        return when (val first = firstStep(profile, candidate, env, token)) {
            is FirstStep.Stopped -> {
                first.result
            }

            is FirstStep.Listed -> {
                belowFloor(first.listing, candidate, contextFloor, Redactor(env.known()))
                    ?: Trial(profile, candidate, capabilities, token, env).run(first.listing, wire)
            }
        }
    }

    /** The secret checked against the trial request, then the listing; a failure of either stops the run. */
    private suspend fun firstStep(
        profile: ProviderProfile,
        candidate: ModelId,
        env: AdapterEnv,
        token: String,
    ): FirstStep =
        try {
            listedUnlessInTrial(profile, candidate, env, token)
        } catch (e: ModelError) {
            FirstStep.Stopped(
                failedWith(ProbeStep.LIST_MODELS, e, Redactor(env.known())),
            )
        }

    /**
     * The listing, unless the run must stop first: the secret is part of the trial, or a plan's
     * catalog does not show [candidate].
     */
    private suspend fun listedUnlessInTrial(
        profile: ProviderProfile,
        candidate: ModelId,
        env: AdapterEnv,
        token: String,
    ): FirstStep {
        val plan = env.planRoute.checkedPlan(profile)
        val secret = env.secret(profile.credential, rejected = null)
        if (secret != null && TrialCall.holds(secret.value, token, candidate)) return FirstStep.Stopped(IN_TRIAL)
        val listing = listing(profile, env, plan, secret)
        return if (plan && (listing == null || candidate !in listing.ids)) {
            FirstStep.Stopped(NOT_IN_CATALOG)
        } else {
            FirstStep.Listed(listing)
        }
    }

    /**
     * The trial call of one "test and save", with the negotiation of optional fields. Its results
     * mask every secret the run sent ([AdapterEnv.known]).
     */
    private inner class Trial(
        val profile: ProviderProfile,
        val candidate: ModelId,
        val capabilities: ModelCapabilities,
        val token: String,
        val env: AdapterEnv,
    ) {
        suspend fun run(
            listing: Listing?,
            wire: WireOptions,
        ): ProbeResult {
            var options = wire
            while (true) {
                val reply =
                    try {
                        val model =
                            adapters.model(
                                profile,
                                ModelInfo(profile.id, candidate, profile.protocol, capabilities),
                                NO_IMAGES,
                                options,
                                env,
                            )
                        model.complete(TrialCall.request(token, model.prepare(null).wire))
                    } catch (e: ModelError) {
                        options =
                            WireNegotiation.without(options, profile.protocol, e, env.statusOf(e)) ?: return failed(e)
                        null
                    }
                if (reply != null) return result(reply, listing, options)
            }
        }

        /**
         * The trial call failed with [error]. Only the echo of a secret ([CredentialEcho]) is
         * [ProbeFailureReason.CREDENTIAL_ECHOED]: a reply past the [ReplyLimits] discards what it
         * streamed as well, and is a bad response of the provider, not of the key; it names the
         * limit instead ([ProbeResult.Failed.pastLimit]).
         */
        private fun failed(error: ModelError): ProbeResult =
            if (error.discardsStreamed) {
                // Fixed text without provider words: masking it would only garble it (a one-letter key).
                ProbeResult.Failed(
                    ProbeStep.TOOL_CALL,
                    error.kind,
                    error.message.orEmpty(),
                    ProbeFailureReason.CREDENTIAL_ECHOED.takeIf { error.message == ECHOED },
                    adapters.limits.pastLimit(error),
                )
            } else {
                failedWith(ProbeStep.TOOL_CALL, error, Redactor(env.known()))
            }

        /**
         * The outcome of a trial that got [reply]. Every secret the run sent masks it, including
         * ones handed out after the listing: an entry holding one is left out of the models.
         */
        private fun result(
            reply: ChatResponse,
            listing: Listing?,
            wire: WireOptions,
        ): ProbeResult {
            val redactor = Redactor(env.known())
            val problem = checkTrialCall(reply, token)
            val verified =
                capabilities.copy(tools = true, verified = capabilities.verified + VerifiedCapability.TOOL_CALL)
            val models = listing?.models?.mapNotNull { it.shownWith(redactor) }
            return problem?.let { (trial, text) -> ProbeResult.Failed(ProbeStep.TOOL_CALL, null, text, trial = trial) }
                ?: ProbeResult.Passed(models, verified, listing?.let { candidate in it.ids }, wire)
        }
    }

    private fun parseListing(
        body: String,
        redactor: Redactor,
        plan: Boolean,
    ): Listing {
        val root =
            try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (ignoredQuotingParseError: SerializationException) {
                // Neither its message nor the body is quoted: an escape no parser has read can hide a secret.
                throw ModelError.BadResponse("model list is not JSON (${Unquoted.size(body)})")
            }
        // A plan's catalog is its models array only.
        val array = if (plan) "models" else "data"
        val entries =
            (if (plan) root?.array("models") else root?.array("data") ?: root?.array("models"))
                ?: throw ModelError.BadResponse("model list has no $array array")
        val objects = entries.filterIsInstance<JsonObject>()
        val shown = if (plan) objects.filter { it["visibility"] == FOR_DISPLAY } else objects
        val listed = shown.mapNotNull { listed(it, plan) }
        return Listing(
            models = listed.mapNotNull { it.shownWith(redactor) }.distinctBy { it.id },
            ids = listed.mapTo(HashSet()) { it.id },
        )
    }

    /**
     * One listing entry, its id as listed (a plan's by `slug` only); an entry whose id is not a
     * usable model id is skipped.
     */
    private fun listed(
        entry: JsonObject,
        plan: Boolean,
    ): ListedModel? {
        val id = (if (plan) entry.str("slug") else entry.str("id") ?: entry.str("slug"))?.let(::modelIdOf)
        id ?: return null
        val modalities =
            entry
                .obj("architecture")
                ?.array("input_modalities")
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val parameters = entry.array("supported_parameters")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return ListedModel(
            id = id,
            contextTokens = (entry.int("context_length") ?: entry.int("context_window"))?.takeIf { it > 0 },
            vision = modalities?.let { "image" in it },
            tools = parameters?.let { "tools" in it },
            displayName = entry.str("display_name")?.trim()?.takeIf(::isDisplayName),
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
     * Why [reply] is not the expected trial call, or `null` when it is. Only a reply that finished
     * as a tool step ([StopReason.TOOL_USE]) verifies anything: one cut at the output limit or
     * left incomplete fails even with the right call. A call recovered from the answer text does
     * not count either: the provider's tool channel is what is being verified. It quotes nothing
     * from the reply (model-layer §2): it says what was wrong, and how long the text was. With it
     * comes the same in English.
     */
    private fun checkTrialCall(
        reply: ChatResponse,
        token: String,
    ): Pair<ProbeTrialProblem, String>? {
        val call = reply.toolCalls.firstOrNull { it.name == TrialCall.TOOL }
        val stop = reply.stopReason
        return when {
            stop != StopReason.TOOL_USE && (call != null || stop != StopReason.END_TURN) -> {
                ProbeTrialProblem.NotFinished(stop) to
                    "the reply did not finish normally (stop reason $stop), so the trial call is not verified"
            }

            call == null -> {
                val text = reply.parts.filterIsInstance<Part.Text>().sumOf { it.text.length }
                ProbeTrialProblem.NoToolCall(text) to
                    "the model answered without calling the trial tool, with $text characters of text"
            }

            reply.providerMetadata?.array(RECOVERED_TOOL_CALLS)?.contains(JsonPrimitive(call.id.value)) == true -> {
                ProbeTrialProblem.WrittenAsText to
                    "the model wrote the trial call into its answer text instead of calling the tool"
            }

            tokenOf(call.argsJson) == token -> {
                null
            }

            else -> {
                ProbeTrialProblem.WrongArguments to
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
        const val LISTING_LIMIT = 8L * 1024 * 1024
    }
}

private val NO_LISTING = setOf(404, 405, 501)

/** The message of the trial's failure when the reply echoed a secret ([CredentialEcho.error]). */
private val ECHOED: String? = CredentialEcho.error().message

/** The plan catalog's `visibility` of the entries meant for display. */
private val FOR_DISPLAY = JsonPrimitive("list")

private const val DISPLAY_NAME_LIMIT = 256

/** A name a model picker can show as it is: 1 to 256 characters, no control or format (bidi) characters. */
private fun isDisplayName(name: String): Boolean =
    name.length in 1..DISPLAY_NAME_LIMIT &&
        name.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }

/**
 * This entry as it may be shown where [redactor]'s secrets must not appear: `null` when its id
 * holds one (left out rather than shown rewritten), without its display name when that does.
 */
private fun ListedModel.shownWith(redactor: Redactor): ListedModel? =
    redactor.verbatim(id.value)?.let { copy(displayName = displayName?.let(redactor::verbatim)) }

/** Where "test and save" stopped before the trial call, or the listing it goes on with. */
private sealed interface FirstStep {
    class Listed(
        val listing: Listing?,
    ) : FirstStep

    class Stopped(
        val result: ProbeResult.Failed,
    ) : FirstStep
}

/**
 * [step] failed with [error]: its words masked with [redactor] (every secret the run sent), and its
 * diagnostic as it is (a run's failing request is its last, so the adapter already checked the
 * diagnostic against every secret the run sent).
 */
private fun failedWith(
    step: ProbeStep,
    error: ModelError,
    redactor: Redactor,
): ProbeResult.Failed =
    ProbeResult.Failed(step, error.kind, redactor.text(error.message.orEmpty()), diagnostic = error.diagnostic)

private val NOT_IN_CATALOG =
    ProbeResult.Failed(
        ProbeStep.TOOL_CALL,
        null,
        "the signed-in ChatGPT account's model list does not show this model; pick one it shows",
        ProbeFailureReason.NOT_IN_CATALOG,
    )

private val IN_TRIAL =
    ProbeResult.Failed(
        ProbeStep.TOOL_CALL,
        null,
        "the API key is part of the trial request's own text, so every correct reply would repeat it and be " +
            "rejected; use another key, or choose no key if this service needs none",
        ProbeFailureReason.CREDENTIAL_IN_TRIAL,
    )

/** The trial call of "test and save": the request and what a correct reply repeats of it. */
private object TrialCall {
    const val TOOL = "confirm_connection"

    /** The trial request asking for [token], sent with [wire] (the probed model's, for no reasoning level). */
    fun request(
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
private val CONTENT_ONLY = WireProfile(OPENAI_MAPPING_VERSION, CredentialKind.NONE)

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

/** Which optional request field a refused trial names (see [ProviderProbe.testAndSave]). */
internal object WireNegotiation {
    /**
     * [options] without the optional field [error] refuses, or `null` when it names none that is
     * still sent. Only the provider's own refusal counts: an [ModelError.InvalidRequest] made from
     * an HTTP [status] in [REFUSALS].
     */
    fun without(
        options: WireOptions,
        protocol: ModelProtocol,
        error: ModelError,
        status: Int?,
    ): WireOptions? {
        val refused = (error as? ModelError.InvalidRequest)?.takeIf { status in REFUSALS } ?: return null
        val param = refused.param?.lowercase(Locale.ROOT)
        val message = refused.detail.lowercase(Locale.ROOT)
        return when (protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS -> chat(options, param, message)
            ModelProtocol.OPENAI_RESPONSES -> responses(options, param)
            ModelProtocol.ANTHROPIC_MESSAGES, ModelProtocol.EXTERNAL -> null
        }
    }

    private fun chat(
        options: WireOptions,
        param: String?,
        message: String,
    ): WireOptions? {
        // A structured param decides; without one, the message must name the (distinctive) field.
        fun names(field: String) = if (param != null) names(param, field) else field in message
        val chat = options.chat
        return when {
            chat.parallelToolCalls &&
                names(
                    PARALLEL_TOOL_CALLS,
                )
            -> options.copy(chat = chat.copy(parallelToolCalls = false))

            chat.streamUsage && names(STREAM_OPTIONS) -> options.copy(chat = chat.copy(streamUsage = false))

            else -> null
        }
    }

    /** `include` is too common a word to look for in a message: only the structured param counts. */
    private fun responses(
        options: WireOptions,
        param: String?,
    ): WireOptions? =
        options
            .takeIf { it.responses.includeEncryptedReasoning && param != null && names(param, INCLUDE) }
            ?.let { it.copy(responses = it.responses.copy(includeEncryptedReasoning = false)) }

    /** Whether [param] is [field] or a part of it (`stream_options.include_usage`, `include[0]`). */
    private fun names(
        param: String,
        field: String,
    ): Boolean = param == field || param.startsWith("$field.") || param.startsWith("$field[")

    /** HTTP statuses of a provider refusing a request field: 400, and 422 (FastAPI-style validation). */
    private val REFUSALS = setOf(Status.BAD_REQUEST, Status.UNPROCESSABLE)
    private const val PARALLEL_TOOL_CALLS = "parallel_tool_calls"
    private const val STREAM_OPTIONS = "stream_options"
    private const val INCLUDE = "include"
}

/** Blobs of the trial request, which has none: any read fails. */
internal val NO_IMAGES: BlobSource = BlobSource { ref -> throw IOException("probe requests carry no images ($ref)") }

/**
 * The failure of a run whose [listing] gives [candidate] a context window below [floor]; `null`
 * without a floor, a listing, the candidate in it or a window for it. A number whose text holds a
 * secret of the run (what [redactor] masks) is left out, of the window and of the message.
 */
private fun belowFloor(
    listing: Listing?,
    candidate: ModelId,
    floor: Long?,
    redactor: Redactor,
): ProbeResult.Failed? {
    val listed = listing?.models?.firstOrNull { it.id == candidate }?.contextTokens
    return if (listed != null && floor != null && listed < floor) {
        val window = WindowBelowFloor(candidate, listed.unlessMasked(redactor), floor.unlessMasked(redactor))
        ProbeResult.Failed(
            ProbeStep.LIST_MODELS,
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
 * A parsed listing. [models] is what may be shown: an entry whose id holds a secret the request
 * sent ([Redactor.verbatim]) is left out rather than shown rewritten ("test and save" filters it
 * again with every secret its run sent). [ids] is every usable id the listing shows (all entries,
 * or a plan catalog's entries for display), for deciding whether the candidate is listed; it never
 * goes into a result.
 */
private class Listing(
    val models: List<ListedModel>,
    val ids: Set<ModelId>,
)

/**
 * A model from a provider's listing. Capability fields are `null` when the listing does not say.
 *
 * @property id the wire model name.
 * @property contextTokens context window, or `null`.
 * @property vision accepts images, or `null`.
 * @property tools supports tool calling, or `null`.
 * @property displayName the listing's `display_name` (the ChatGPT plan catalog has one), to show
 *   instead of [id]; `null` when there is none, or none a picker can show as it is.
 */
public data class ListedModel(
    val id: ModelId,
    val contextTokens: Int? = null,
    val vision: Boolean? = null,
    val tools: Boolean? = null,
    val displayName: String? = null,
)

/** Which "test and save" step failed. */
public enum class ProbeStep {
    /** `GET /models`. */
    LIST_MODELS,

    /** The trial tool call. */
    TOOL_CALL,
}

/** Outcome of [ProviderProbe.testAndSave]. */
public sealed interface ProbeResult {
    /**
     * Both steps passed.
     *
     * @property models the listing, or `null` when the provider has none.
     * @property capabilities the input capabilities with the verified tool call.
     * @property candidateListed whether the listing contains the candidate; `null` without a listing.
     *   Always `true` with ChatGPT plan sign-in: a candidate the catalog does not show fails first.
     * @property wire the request shape the trial passed with; save it with the profile.
     */
    public data class Passed(
        val models: List<ListedModel>?,
        val capabilities: ModelCapabilities,
        val candidateListed: Boolean?,
        val wire: WireOptions,
    ) : ProbeResult

    /**
     * A step failed.
     *
     * @property step which one.
     * @property kind the classified error, or `null` when no request failed (the model answered but
     *   not with the trial call, or the run stopped before the trial).
     * @property message what went wrong, with the provider's own words when it sent any.
     * @property reason why the key made it fail, for the UI to say so without reading [message];
     *   `null` for every other failure.
     * @property pastLimit the limit of the adapters' [ReplyLimits] the trial reply went past, for the
     *   UI to say so without reading [message]; `null` for every other failure.
     * @property trial what was wrong with a trial reply that came back (no [kind], no [reason]), for
     *   the UI to say so in its own words: [message] says the same in English. `null` otherwise.
     * @property window the listing's window for the candidate when it is below the caller's floor
     *   (no [kind], [message] says the same in English); `null` for every other failure.
     * @property diagnostic a ChatGPT plan failure's [ErrorDiagnostic] (a code or request id that one
     *   of the run's secrets would mask is left out); `null` for every other failure.
     */
    public data class Failed(
        val step: ProbeStep,
        val kind: ModelErrorKind?,
        val message: String,
        val reason: ProbeFailureReason? = null,
        val pastLimit: PastLimit? = null,
        val trial: ProbeTrialProblem? = null,
        val window: WindowBelowFloor? = null,
        val diagnostic: ErrorDiagnostic? = null,
    ) : ProbeResult
}

/**
 * The listing gives [model] a context window ([listed]) below the smallest the caller runs it with
 * ([floor], the `contextFloor` of [ProviderProbe.testAndSave]): the run stopped before the trial.
 * Either is `null` when its decimal text holds a secret the run sent (a key of digits).
 */
public data class WindowBelowFloor(
    val model: ModelId,
    val listed: Int?,
    val floor: Long?,
)

/** What was wrong with a trial reply that came back ([ProbeResult.Failed.trial]). */
public sealed interface ProbeTrialProblem {
    /** The reply ended for [stop], not as the trial's tool call, so the call is not verified. */
    public data class NotFinished(
        val stop: StopReason,
    ) : ProbeTrialProblem

    /** The model answered with [textChars] characters of text and did not call the trial tool. */
    public data class NoToolCall(
        val textChars: Int,
    ) : ProbeTrialProblem

    /** The model wrote the trial call into its answer text instead of calling the tool. */
    public data object WrittenAsText : ProbeTrialProblem

    /** The trial tool got arguments without the token it was asked for. */
    public data object WrongArguments : ProbeTrialProblem
}

/**
 * Why the key failed "test and save" ([ProbeResult.Failed.reason]). Keys are matched exactly,
 * however short (model-layer §2); for both, the UI suggests another key, or no key
 * (`Credential.None`) for a service that needs none.
 */
public enum class ProbeFailureReason {
    /** The trial reply held the key (or a key the run sent before) and was rejected. */
    CREDENTIAL_ECHOED,

    /** The key is part of the trial request's own text, so no request was sent. */
    CREDENTIAL_IN_TRIAL,

    /** A ChatGPT plan's model catalog does not show the candidate, so no trial request was sent. */
    NOT_IN_CATALOG,
}
