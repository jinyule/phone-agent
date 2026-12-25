package dev.phoneagent.app.model.setup

import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SUPPORTED_PROTOCOLS
import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.app.model.settings.WindowSource
import dev.phoneagent.app.model.settings.serverContextFloor
import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.sentAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * What the user (or the debug injection) filled in for one provider. [apiKey] lives only here and
 * in memory: [toString] leaves it out, and nothing persists the form.
 *
 * @property presetId the preset, or `null` for a custom provider.
 * @property baseUrl the address; a preset starts with its own.
 * @property protocol a custom provider's protocol; a preset's is its own.
 * @property auth whether a key is sent.
 * @property apiKey the key typed in; blank keeps the stored key of the same provider while
 *   [baseUrl] is on the origin it was saved for (see [storedKeyRef]).
 * @property headers extra non-secret headers.
 * @property mainModel the model that drives tasks (required).
 * @property lightModel the model for small judgments; blank follows the main model.
 * @property visionModel the model that reads screenshots; blank follows the main model.
 * @property visionImages whether [visionModel] (or, when blank, the main model) accepts images,
 *   when the provider's model list does not say.
 * @property contextTokens the main model's context window, `null` when not given. It wins over the
 *   provider's model list and applies to the main model only: the light and vision models (when
 *   they are other models) take the list's value, else what the protocol knows of them, else the
 *   one stored for them, else [DEFAULT_CONTEXT_TOKENS]. Editing saved settings starts with the main
 *   model's stored value, and naming another main model starts over from that model's
 *   ([editedFrom]); a stored [DEFAULT_CONTEXT_TOKENS] that nothing named ([WindowSource.DEFAULT])
 *   is left out, so the field stays empty until the user fills it in.
 */
internal data class ProviderForm(
    val presetId: String?,
    val baseUrl: String,
    val protocol: ModelProtocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
    val auth: AuthChoice,
    val apiKey: String = "",
    val headers: Map<String, String> = emptyMap(),
    val mainModel: String = "",
    val lightModel: String = "",
    val visionModel: String = "",
    val visionImages: Boolean = false,
    val contextTokens: Int? = null,
) {
    /** The preset this form starts from, or `null` for a custom provider (or an unknown id). */
    val preset: FormPreset? get() = presetId?.let(FormPreset::byId)

    /** The provider id the settings store this form under: the preset's, or [CUSTOM_PROVIDER]. */
    val providerId: ProviderId get() = ProviderId(presetId ?: CUSTOM_PROVIDER)

    /** The protocol requests use. */
    val effectiveProtocol: ModelProtocol get() = preset?.protocol ?: protocol

    /** The key as it would be sent: trimmed, like the adapters trim it. */
    val typedKey: String get() = apiKey.trim()

    /** The distinct models the form names, main first: what "test and save" checks. */
    val models: List<String>
        get() = listOf(mainModel, lightModel, visionModel).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    override fun toString(): String =
        "ProviderForm(presetId=$presetId, baseUrl=$baseUrl, protocol=$protocol, auth=$auth, " +
            "apiKey=${if (apiKey.isEmpty()) "<empty>" else "<${apiKey.length} chars>"}, headers=${headers.keys}, " +
            "mainModel=$mainModel, lightModel=$lightModel, visionModel=$visionModel, " +
            "visionImages=$visionImages, contextTokens=$contextTokens)"

    /** The profile this form describes with [credential]; throws [IllegalArgumentException] like [ProviderProfile]. */
    fun profile(credential: Credential): ProviderProfile {
        val url = baseUrl.trim()
        val preset = preset
        val profile =
            preset?.profile(providerId, credential, url)
                ?: ProviderProfile(
                    id = providerId,
                    displayName = hostOf(url) ?: CUSTOM_PROVIDER,
                    protocol = protocol,
                    baseUrl = url,
                    credential = credential,
                )
        return if (headers.isEmpty()) profile else profile.copy(headers = headers)
    }

    companion object {
        /** The provider id of a form without a preset. */
        const val CUSTOM_PROVIDER: String = "custom"

        /** The context window assumed when neither the listing nor the form names one. */
        const val DEFAULT_CONTEXT_TOKENS: Int = 128_000

        /**
         * Below this many characters a key gets the short-key hint: the adapters reject every reply
         * that contains the key, matched exactly at any length (model-layer §2), so a placeholder
         * like `x` makes replies fail often.
         */
        const val SHORT_KEY_CHARS: Int = 8

        /**
         * The form that edits [settings]' main provider, with an empty key field (keeping the stored
         * key) and the main model's stored context window unless it is the default ([typedWindow]),
         * or a new custom form when there are none, or when the main model is a ChatGPT plan's, which
         * no form edits ([PlanSetup]). Saving it unchanged saves the same capabilities again.
         */
        fun of(settings: ModelSettings?): ProviderForm {
            val main = settings?.binding(ModelRole.MAIN)
            val saved = main?.let { settings.target(it) }?.first
            val provider = saved?.takeIf { it.profile.credential !is Credential.ChatGptPlan }
            return if (settings == null || main == null ||
                provider == null
            ) {
                start(null)
            } else {
                editing(settings, main, provider)
            }
        }

        private fun editing(
            settings: ModelSettings,
            main: RoleBinding,
            provider: StoredProvider,
        ): ProviderForm {
            val profile = provider.profile

            fun role(role: ModelRole) =
                settings.roles[role]
                    ?.takeIf { it.provider == profile.id }
                    ?.model
                    ?.value
                    .orEmpty()

            fun stored(model: String) = provider.models.firstOrNull { it.id.value == model }
            val vision = role(ModelRole.VISION).ifEmpty { main.model.value }
            return ProviderForm(
                presetId = profile.preset?.takeIf { it == profile.id.value },
                baseUrl = profile.baseUrl,
                protocol = profile.protocol,
                auth = if (profile.credential == Credential.None) AuthChoice.NONE else AuthChoice.API_KEY,
                headers = profile.headers,
                mainModel = main.model.value,
                lightModel = role(ModelRole.LIGHT),
                visionModel = role(ModelRole.VISION),
                visionImages = stored(vision)?.capabilities?.vision == true,
                contextTokens = typedWindow(stored(main.model.value)),
            )
        }

        /**
         * A new form for [preset] (`null`: custom). A preset that needs no key starts with no
         * authentication; every other form starts with a key. The Claude API starts with its
         * default models ([prefilledFor]).
         */
        fun start(preset: FormPreset?): ProviderForm =
            ProviderForm(
                presetId = preset?.id,
                baseUrl = preset?.baseUrl.orEmpty(),
                protocol = preset?.protocol ?: ModelProtocol.OPENAI_CHAT_COMPLETIONS,
                auth = if (preset?.needsKey == false) AuthChoice.NONE else AuthChoice.API_KEY,
            ).prefilledFor(preset)
    }

    /**
     * This form with the default models of [preset] when it has some and the main and light model
     * fields are both blank: for the Claude API, [AnthropicPresets.MAIN_MODEL] (which also reads
     * the screenshots, so images are on) and [AnthropicPresets.LIGHT_MODEL] (model-layer §3.3).
     * Models the user typed are kept.
     */
    private fun prefilledFor(preset: FormPreset?): ProviderForm =
        if (preset == FormPreset.Anthropic && mainModel.isBlank() && lightModel.isBlank()) {
            copy(
                mainModel = AnthropicPresets.MAIN_MODEL.value,
                lightModel = AnthropicPresets.LIGHT_MODEL.value,
                visionImages = true,
            )
        } else {
            this
        }

    /**
     * This form as an edit of [before] leaves it. When the edit names another main model (spaces
     * around it aside) and leaves the context window as it was, the window becomes the one
     * [settings] store for that model under this provider, or `null` when they store none or only
     * the default ([typedWindow]; then the provider's model list, else [DEFAULT_CONTEXT_TOKENS],
     * decides when saving): a window typed for the old model does not carry over. Any other edit
     * keeps the window it gives.
     */
    fun editedFrom(
        before: ProviderForm,
        settings: ModelSettings?,
    ): ProviderForm {
        val model = mainModel.trim()
        if (model == before.mainModel.trim() || contextTokens != before.contextTokens) return this
        val stored =
            settings
                ?.providers
                ?.firstOrNull { it.profile.id == providerId }
                ?.models
                ?.firstOrNull { it.id.value == model }
        return copy(contextTokens = typedWindow(stored))
    }

    /**
     * This form moved to [preset] (`null`: custom): its address and authentication, keeping what was
     * typed. The typed key stays only when the address stays on the same origin (custom keeps the
     * address; the "use the preset" hint moves to the same official address); another preset
     * starts with an empty key, so a key typed for one provider is never sent to another. The
     * Claude API fills in its default models when neither the main nor the light model is typed
     * ([prefilledFor]).
     */
    fun switchedTo(preset: FormPreset?): ProviderForm {
        val url = preset?.baseUrl ?: baseUrl
        return start(preset)
            .copy(
                baseUrl = url,
                protocol = preset?.protocol ?: effectiveProtocol,
                apiKey = apiKey.takeIf { originOf(url) == originOf(baseUrl) }.orEmpty(),
                headers = headers,
                mainModel = mainModel,
                lightModel = lightModel,
                visionModel = visionModel,
                visionImages = visionImages,
                contextTokens = contextTokens,
            ).prefilledFor(preset)
    }
}

/**
 * Whether the settings page asks for the context window of [form]'s main model: [settings] store
 * that model under the form's provider with the default window nothing named
 * ([WindowSource.DEFAULT]), and the form gives none. A window typed in ends it; once saved, the
 * window is the user's and the form starts with it.
 */
internal fun asksForWindow(
    form: ProviderForm,
    settings: ModelSettings?,
): Boolean =
    form.contextTokens == null &&
        settings
            ?.providers
            ?.firstOrNull { it.profile.id == form.providerId }
            ?.models
            ?.firstOrNull { it.id.value == form.mainModel.trim() }
            ?.windowSource == WindowSource.DEFAULT

/**
 * The window a form starts with for [model] as stored: its context window, or `null` when there is
 * none or it is the default nothing named ([WindowSource.DEFAULT]). Put into the form, the default
 * would be saved as the user's and the settings page would stop asking for the real one.
 */
private fun typedWindow(model: StoredModel?): Int? =
    model?.takeIf { it.windowSource != WindowSource.DEFAULT }?.capabilities?.contextTokens

/**
 * The ref of the key stored for [form]'s provider in [settings] that a blank key field keeps, or
 * `null` when there is none to keep. A stored key is only ever sent to the origin (scheme, host and
 * port) it was saved for: another path on the same server keeps it, another host, port or scheme
 * does not, and the form then needs a key typed for the new address. Whether the stored key is
 * still readable is the caller's check.
 */
internal fun storedKeyRef(
    form: ProviderForm,
    settings: ModelSettings?,
): SecretRef? {
    val profile = settings?.providers?.firstOrNull { it.profile.id == form.providerId }?.profile
    val ref = (profile?.credential as? Credential.ApiKey)?.secretRef
    val origin = originOf(form.baseUrl)
    val sameOrigin = origin != null && profile != null && origin == originOf(profile.baseUrl)
    return ref?.takeIf { form.auth == AuthChoice.API_KEY && sameOrigin }
}

/**
 * Whether [form], its key field blank, keeps the key of a profile [settings] saved with another
 * protocol ([storedKeyRef]): keys are bound to the origin, not the protocol (model-layer §4.1).
 */
internal fun keepsKeyAcrossProtocols(
    form: ProviderForm,
    settings: ModelSettings?,
): Boolean {
    val stored = settings?.providers?.firstOrNull { it.profile.id == form.providerId }?.profile
    return form.typedKey.isEmpty() &&
        stored?.protocol != form.effectiveProtocol &&
        storedKeyRef(form, settings) != null
}

/** How a provider authenticates, as the form offers it. */
internal enum class AuthChoice {
    /** No authentication ([Credential.None]): local servers. */
    NONE,

    /** An API key. */
    API_KEY,
}

/** Something that keeps a form from being tested. */
internal enum class FormProblem {
    /** No main model. */
    MAIN_MODEL_MISSING,

    /** A model name that cannot be a model id (too long, control characters). */
    MODEL_ID_INVALID,

    /** A key is chosen but none is typed, and none is stored for this provider. */
    KEY_MISSING,

    /** The key holds characters an HTTP header cannot carry. */
    KEY_NOT_HEADER_SAFE,

    /**
     * The key is part of another field the form sends, shows or saves as it is: a model name, the
     * address, a header's name or value ([FormCheck.problems]). Nothing was sent or saved.
     */
    KEY_IN_OTHER_FIELD,

    /**
     * The address is not `https://host[:port][/path]` with a port in 1..65535, or plain `http` to a
     * host that is not local.
     */
    BASE_URL_INVALID,

    /** A header name looks like a credential, or a value is not valid HTTP. */
    HEADER_INVALID,

    /** A preset id this app does not know. */
    UNKNOWN_PRESET,

    /** A protocol this app cannot call yet. */
    PROTOCOL_UNSUPPORTED,

    /** A context window that is not positive. */
    CONTEXT_INVALID,

    /**
     * The main model's context window is not above the point where the server compacts the
     * conversation ([FormCheck.compactionFloor] on the Claude API): its requests would be refused
     * before they are sent.
     */
    CONTEXT_BELOW_COMPACTION,

    /** A vision model is named but not marked as accepting images. */
    VISION_NEEDS_IMAGES,

    /**
     * The HTTP client refused to build a request that passed the checks above (its address or a
     * header): the checks and the client disagree. The refused request was not sent, and nothing
     * was saved.
     */
    NOT_SENDABLE,
}

/** Advice shown with a form; none of it keeps the form from being tested. */
internal sealed interface FormHint {
    /** The key is shorter than [ProviderForm.SHORT_KEY_CHARS]: suggest no authentication for local services. */
    data object ShortKey : FormHint

    /** A custom address is [preset]'s official one (model-layer §4.1 step 5): suggest the preset. */
    data class UsePreset(
        val preset: FormPreset,
    ) : FormHint

    /**
     * The form calls the Claude API, whose requests turn on server-side context compaction and,
     * for the models that have one, the server-side fallback after a refusal (model-layer §3.3).
     */
    data object ServerSideOn : FormHint
}

/** Checks of a [ProviderForm] that need no network. */
internal object FormCheck {
    /**
     * What keeps [form] from being tested; empty when it can be. [hasStoredKey] is whether the
     * provider already has a readable stored key that a blank key field keeps; [key] is the key the
     * run would send (typed or kept), or `null` for none or one that cannot be read. Where a key
     * counts as part of a field: [keyInFields].
     */
    fun problems(
        form: ProviderForm,
        hasStoredKey: Boolean,
        key: String?,
    ): List<FormProblem> =
        listOfNotNull(
            FormProblem.UNKNOWN_PRESET.takeIf { form.presetId != null && form.preset == null },
            FormProblem.PROTOCOL_UNSUPPORTED.takeIf { form.effectiveProtocol !in SUPPORTED_PROTOCOLS },
            FormProblem.MAIN_MODEL_MISSING.takeIf { form.mainModel.isBlank() },
            FormProblem.MODEL_ID_INVALID.takeIf { form.models.any { name -> !isModelId(name) } },
            keyProblem(form, hasStoredKey),
            FormProblem.KEY_IN_OTHER_FIELD.takeIf { key != null && keyInForm(key, form) },
            FormProblem.CONTEXT_INVALID.takeIf { (form.contextTokens ?: MIN_CONTEXT_TOKENS) < MIN_CONTEXT_TOKENS },
            FormProblem.CONTEXT_BELOW_COMPACTION.takeIf { compactionFloor(form) != null },
            FormProblem.VISION_NEEDS_IMAGES.takeIf { form.visionModel.isNotBlank() && !form.visionImages },
        ) + profileProblems(form)

    /**
     * Advice for [form]: a short key, an official address in a custom form, what the Claude API's
     * requests turn on.
     */
    fun hints(form: ProviderForm): List<FormHint> =
        listOfNotNull(
            FormHint.ShortKey.takeIf {
                form.auth == AuthChoice.API_KEY && form.typedKey.isNotEmpty() &&
                    form.typedKey.length < ProviderForm.SHORT_KEY_CHARS
            },
            officialPreset(form)?.let { FormHint.UsePreset(it) },
            FormHint.ServerSideOn.takeIf { serverSideOn(form) },
        )

    /** Whether [form] calls the Claude API with a model whose requests turn on server-side features. */
    private fun serverSideOn(form: ProviderForm): Boolean =
        form.effectiveProtocol == ModelProtocol.ANTHROPIC_MESSAGES &&
            AnthropicPresets.isOfficial(form.baseUrl.trim()) &&
            form.models.any { name -> isModelId(name) && AnthropicPresets.hasServerContext(ModelId(name)) }

    private fun officialPreset(form: ProviderForm): FormPreset? =
        if (form.presetId == null) FormPreset.matchingOfficial(form.baseUrl) else null

    /**
     * The smallest window the main model takes ([serverContextFloor]) when the window [form] gives
     * is at least the loop's minimum but below it ([FormProblem.CONTEXT_BELOW_COMPACTION]); `null`
     * when it is not, when the form gives none, or when its address or main model does not make a
     * profile (reported otherwise).
     */
    fun compactionFloor(form: ProviderForm): Long? {
        val tokens = form.contextTokens?.takeIf { it >= MIN_CONTEXT_TOKENS } ?: return null
        return serverFloor(form)?.takeIf { tokens < it }
    }

    /** [serverContextFloor] of [form]'s main model; `null` when its address or main model makes no profile. */
    private fun serverFloor(form: ProviderForm): Long? =
        try {
            serverContextFloor(form.profile(Credential.None), ModelId(form.mainModel.trim()))
        } catch (ignoredInvalid: IllegalArgumentException) {
            // An address, header or model name that fails is its own problem.
            null
        }

    /** Whether [key] is part of the address, a header or a model name of [form] ([keyInFields]). */
    private fun keyInForm(
        key: String,
        form: ProviderForm,
    ): Boolean = keyInFields(key, form.baseUrl, form.headers, listOf(form.mainModel, form.lightModel, form.visionModel))

    private fun keyProblem(
        form: ProviderForm,
        hasStoredKey: Boolean,
    ): FormProblem? =
        when {
            form.auth != AuthChoice.API_KEY -> null
            form.typedKey.isEmpty() -> FormProblem.KEY_MISSING.takeUnless { hasStoredKey }
            form.typedKey.any { it < ' ' || it > '~' } -> FormProblem.KEY_NOT_HEADER_SAFE
            else -> null
        }

    /**
     * The address and the headers, checked by building the profile (it never echoes either); not
     * for an unknown preset or protocol, which are reported as such and make no profile.
     */
    private fun profileProblems(form: ProviderForm): List<FormProblem> {
        val bare = form.copy(headers = emptyMap())
        return when {
            form.presetId != null && form.preset == null -> emptyList()
            form.effectiveProtocol !in SUPPORTED_PROTOCOLS -> emptyList()
            !builds(bare) -> listOf(FormProblem.BASE_URL_INVALID)
            !builds(form) -> listOf(FormProblem.HEADER_INVALID)
            else -> emptyList()
        }
    }

    private fun builds(form: ProviderForm): Boolean =
        try {
            form.profile(Credential.None)
            true
        } catch (ignoredInvalid: IllegalArgumentException) {
            // The profile's own check; its message is not shown.
            false
        }

    private fun isModelId(name: String): Boolean =
        try {
            ModelId(name)
            true
        } catch (ignoredInvalid: IllegalArgumentException) {
            // Shown as MODEL_ID_INVALID.
            false
        }
}

/**
 * Whether [key] is part of the text, besides the key, that a provider's requests send and its
 * settings and reports show or save: in [baseUrl] as written and as the HTTP client sends it
 * ([sentAddress]: its normalized form, and its path decoded), in its host in any case, in its path
 * with escapes decoded (what the server reads); in a header name in any case (HTTP/2 sends them in
 * lower case); in a header value or one of [models] as written. Keys are matched exactly, however
 * short (model-layer §2). [key] is the key as sent ([asSent]).
 */
internal fun keyInFields(
    key: String,
    baseUrl: String,
    headers: Map<String, String>,
    models: Collection<String>,
): Boolean {
    val address = uriOrNull(baseUrl)
    val asWritten = listOf(baseUrl) + sentAddress(baseUrl) + listOfNotNull(address?.path) + headers.values + models
    val anyCase = listOfNotNull(address?.host) + headers.keys
    return asWritten.any { key in it } || anyCase.any { it.contains(key, ignoreCase = true) }
}

/** A stored or typed [key] as the adapters send it (trimmed), or `null` when that leaves nothing. */
internal fun asSent(key: String): String? = key.trim().takeIf { it.isNotEmpty() }

/** [url] parsed, its path decoded, or `null` when it is not a URI (the profile's own check reports it). */
private fun uriOrNull(url: String): URI? =
    try {
        URI(url.trim())
    } catch (ignoredNotUri: URISyntaxException) {
        // Only the text as written is compared.
        null
    }

/**
 * The origin of [url]: scheme and host in lower case, and the port, the scheme's default when none
 * is written. `null` when [url] has no scheme or host.
 */
private fun originOf(url: String): String? =
    try {
        val uri = URI(url.trim())
        val scheme = uri.scheme?.lowercase()
        val port =
            when {
                uri.port != -1 -> uri.port
                scheme == "https" -> HTTPS_PORT
                else -> HTTP_PORT
            }
        uri.host?.let { host -> scheme?.let { "$it://${host.lowercase()}:$port" } }
    } catch (ignoredNotUri: URISyntaxException) {
        // No origin: nothing stored is kept for it.
        null
    }

private const val HTTP_PORT = 80
private const val HTTPS_PORT = 443

/** The host of [url] as a label, or `null` when it has none. */
private fun hostOf(url: String): String? =
    try {
        URI(url).host
    } catch (ignoredNotUri: URISyntaxException) {
        // The profile's own check reports the address.
        null
    }
