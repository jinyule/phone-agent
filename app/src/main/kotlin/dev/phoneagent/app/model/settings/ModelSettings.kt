package dev.phoneagent.app.model.settings

import dev.phoneagent.app.model.credential.isVaultRef
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.openai.ProviderPresets
import dev.phoneagent.core.model.openai.WireOptions
import kotlinx.serialization.Serializable

/**
 * The non-secret model settings (`filesDir/model-settings.json`): the providers that passed "test
 * and save", each with the request options it passed with (OpenAI protocols) and the models it was
 * checked with, and which model serves each role. Keys are in the credential store, referenced by
 * [Credential.ApiKey.secretRef]. Field names are the file format: renaming one means raising
 * [version] and migrating.
 *
 * @property version format version, [CURRENT_VERSION].
 * @property providers the configured providers.
 * @property roles the model of each role; [ModelRole.MAIN] is required, the others follow it when
 *   absent.
 */
@Serializable
internal data class ModelSettings(
    val version: Int = CURRENT_VERSION,
    val providers: List<StoredProvider>,
    val roles: Map<ModelRole, RoleBinding>,
) {
    /** What is wrong with these settings, or `null` when they can be used. Checked on load and before save. */
    fun problem(): SettingsProblem? =
        when {
            version != CURRENT_VERSION -> {
                SettingsProblem(SettingsProblemKind.UNSUPPORTED_VERSION, "version")
            }

            providers.map { it.profile.id }.toSet().size != providers.size -> {
                SettingsProblem(SettingsProblemKind.DUPLICATE_PROVIDER, "providers")
            }

            else -> {
                providers.withIndex().firstNotNullOfOrNull { (index, provider) ->
                    provider.problemKind()?.let { SettingsProblem(it, providerAt(index)) }
                } ?: rolesProblem()
            }
        }

    /** The binding of [role], following [ModelRole.MAIN] when it has none of its own. */
    fun binding(role: ModelRole): RoleBinding = roles[role] ?: roles.getValue(ModelRole.MAIN)

    /** The provider and model [binding] names; both exist once [problem] is `null`. */
    fun target(binding: RoleBinding): Pair<StoredProvider, StoredModel>? {
        val provider = providers.firstOrNull { it.profile.id == binding.provider }
        val model = provider?.models?.firstOrNull { it.id == binding.model }
        return if (provider != null && model != null) provider to model else null
    }

    /** What the main model's requests are authenticated with, once [problem] is `null`. */
    fun mainCredential(): Credential {
        val main = binding(ModelRole.MAIN).provider
        return providers.first { it.profile.id == main }.profile.credential
    }

    /**
     * These settings without the providers that use the ChatGPT sign-in [ref], and without the roles
     * they served; `null` when no main model is left.
     */
    fun without(ref: SecretRef): ModelSettings? {
        val kept = providers.filter { it.profile.credential != Credential.ChatGptPlan(ref) }
        val ids = kept.map { it.profile.id }
        val served = roles.filterValues { it.provider in ids }
        return copy(providers = kept, roles = served).takeIf { ModelRole.MAIN in served }
    }

    /** Every API key's ref the providers use: what the credential store keeps. */
    fun refs(): Set<SecretRef> =
        providers.mapNotNullTo(HashSet()) { (it.profile.credential as? Credential.ApiKey)?.secretRef }

    private fun rolesProblem(): SettingsProblem? {
        if (ModelRole.MAIN !in roles) return SettingsProblem(SettingsProblemKind.NO_MAIN_MODEL, "roles")
        return roles.entries.firstNotNullOfOrNull { (role, binding) -> roleProblem(role, binding) }
    }

    private fun roleProblem(
        role: ModelRole,
        binding: RoleBinding,
    ): SettingsProblem? {
        val (provider, model) =
            target(binding)
                ?: return SettingsProblem(SettingsProblemKind.UNKNOWN_MODEL, "roles.$role")
        val capabilities = model.capabilities
        val window = capabilities.contextTokens.toLong()
        val kind =
            when {
                role == ModelRole.MAIN && !capabilities.canDrive() -> {
                    SettingsProblemKind.MAIN_WITHOUT_TOOLS
                }

                role == ModelRole.MAIN && window < mainContextFloor(provider.profile, model.id) -> {
                    SettingsProblemKind.MAIN_CONTEXT_TOO_SMALL
                }

                window < serverContextFloor(provider.profile, model.id) -> {
                    SettingsProblemKind.CONTEXT_BELOW_SERVER_THRESHOLD
                }

                role == ModelRole.VISION && !capabilities.vision -> {
                    SettingsProblemKind.VISION_WITHOUT_IMAGES
                }

                else -> {
                    null
                }
            }
        return kind?.let { SettingsProblem(it, "roles.$role") }
    }

    companion object {
        /** The format this app reads and writes. */
        const val CURRENT_VERSION: Int = 1
    }
}

/** Whether a model may drive tasks: it calls tools, and "test and save" saw it do so. */
private fun ModelCapabilities.canDrive(): Boolean = tools && VerifiedCapability.TOOL_CALL in verified

/**
 * One provider that passed "test and save".
 *
 * @property profile where and how to call it; validated when it is read.
 * @property wire for the OpenAI protocols, the request options the trial passed with
 *   ([dev.phoneagent.core.model.openai.ProbeResult.Passed.wire]); `null` for Anthropic Messages,
 *   whose requests send the recommended settings of their endpoint and model
 *   ([dev.phoneagent.core.model.anthropic.AnthropicSettings.defaultsFor]), as its trial did. Files
 *   written before Anthropic Messages always have them.
 * @property models the models "test and save" checked, with their capabilities.
 */
@Serializable
internal data class StoredProvider(
    val profile: ProviderProfile,
    val wire: WireOptions?,
    val models: List<StoredModel>,
) {
    /** What is wrong with this provider alone, or `null`; [ModelSettings.problem] says where it is. */
    fun problemKind(): SettingsProblemKind? =
        when {
            profile.protocol !in SUPPORTED_PROTOCOLS -> SettingsProblemKind.UNSUPPORTED_PROTOCOL
            !knowsPreset() -> SettingsProblemKind.UNKNOWN_PRESET
            !signInFits() -> SettingsProblemKind.SIGN_IN_DOES_NOT_FIT
            !fits() -> SettingsProblemKind.OPTIONS_DO_NOT_FIT
            models.map { it.id }.toSet().size != models.size -> SettingsProblemKind.DUPLICATE_MODEL
            else -> null
        }

    /** Whether the profile names no preset, or one of its protocol's. */
    private fun knowsPreset(): Boolean {
        val preset = profile.preset ?: return true
        return if (profile.protocol == ModelProtocol.ANTHROPIC_MESSAGES) {
            preset == AnthropicPresets.ID
        } else {
            ProviderPresets.byId(preset) != null
        }
    }

    /**
     * Whether a ChatGPT sign-in and the ChatGPT preset come together, at the preset's own address, and
     * the sign-in's ref is one a record can be kept under: a token goes nowhere else. A profile of
     * another protocol has no such sign-in ([ProviderProfile]).
     */
    private fun signInFits(): Boolean {
        val preset = ProviderPresets.CHATGPT
        val signIn = profile.credential as? Credential.ChatGptPlan
        return if (signIn == null) {
            profile.preset != preset.id
        } else {
            profile.preset == preset.id && profile.baseUrl == preset.baseUrl && isVaultRef(signIn.sessionRef)
        }
    }

    /** Whether the saved options are there exactly when the protocol has them, and fit the route. */
    private fun fits(): Boolean {
        val options = wire ?: return profile.protocol == ModelProtocol.ANTHROPIC_MESSAGES
        return profile.protocol != ModelProtocol.ANTHROPIC_MESSAGES &&
            try {
                options.requireFits(profile)
                true
            } catch (ignoredDoesNotFit: IllegalArgumentException) {
                // Reported as a kind with the provider id; the message adds nothing the user can act on.
                false
            }
    }
}

/**
 * A model "test and save" checked, by its wire name.
 *
 * @property id the model.
 * @property capabilities what it can do, its context window among them.
 * @property windowSource where its context window came from; `null` in files written before the
 *   app kept it, read like any source but [WindowSource.DEFAULT].
 */
@Serializable
internal data class StoredModel(
    val id: ModelId,
    val capabilities: ModelCapabilities,
    val windowSource: WindowSource? = null,
)

/**
 * Where a stored context window came from. Only [DEFAULT] is a guess: the settings page asks the
 * user to fill the main model's in, and a task whose main model has it prunes as if the window
 * were smaller (`ProductConfig.windowGuessed`). The names are the file format.
 */
@Serializable
internal enum class WindowSource {
    /** The user typed it into the form. */
    FORM,

    /** The provider's model list. */
    LISTING,

    /** What the app knows of the model (the Claude API preset). */
    KNOWN_MODEL,

    /** Nothing named one: [dev.phoneagent.app.model.setup.ProviderForm.DEFAULT_CONTEXT_TOKENS]. */
    DEFAULT,
}

/** Which provider and model serve a role. */
@Serializable
internal data class RoleBinding(
    val provider: ProviderId,
    val model: ModelId,
)

/**
 * Why settings cannot be used; [where] is the field path, never a value from the file: a provider
 * is named by its place in the list ([providerAt]), not by its id, which a hand-edited file could
 * make anything, the key included.
 */
internal data class SettingsProblem(
    val kind: SettingsProblemKind,
    val where: String?,
)

/** The kinds of [SettingsProblem]; the UI shows one text per kind. */
internal enum class SettingsProblemKind {
    /** The file is there but cannot be read (no permission, a directory in its place, a failed read). */
    UNREADABLE_FILE,

    /** Not JSON, or not the shape of the settings. */
    MALFORMED,

    /** A value the format rejects (a profile, an id or capabilities that fail validation). */
    INVALID_VALUE,

    /** A version this app does not read. */
    UNSUPPORTED_VERSION,

    /** Two providers share an id. */
    DUPLICATE_PROVIDER,

    /** A provider lists a model twice. */
    DUPLICATE_MODEL,

    /** A protocol this app cannot call yet. */
    UNSUPPORTED_PROTOCOL,

    /** A preset id this app does not know. */
    UNKNOWN_PRESET,

    /**
     * A ChatGPT sign-in with another provider or address than ChatGPT's own, or ChatGPT's without
     * one, or one no sign-in record can be kept for.
     */
    SIGN_IN_DOES_NOT_FIT,

    /** The saved request options do not fit the provider's route. */
    OPTIONS_DO_NOT_FIT,

    /** No model for [ModelRole.MAIN]. */
    NO_MAIN_MODEL,

    /** A role names a provider or model that is not configured. */
    UNKNOWN_MODEL,

    /** The main model does not call tools, or "test and save" did not see it do so. */
    MAIN_WITHOUT_TOOLS,

    /** The vision model does not accept images. */
    VISION_WITHOUT_IMAGES,

    /**
     * The main model's context window is below what the agent loop needs
     * ([dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS]) or, for Anthropic Messages, not above the
     * server-side threshold its requests send ([mainContextFloor]).
     */
    MAIN_CONTEXT_TOO_SMALL,

    /**
     * Another role's model has a context window not above the server-side threshold its requests
     * send ([serverContextFloor]): the adapter would refuse to make it.
     */
    CONTEXT_BELOW_SERVER_THRESHOLD,

    /**
     * A provider's stored key is part of its address, a header or one of its model names: text
     * that its requests send and the settings show as it is. Written before the save checked it,
     * or by hand; the key is not quoted anywhere.
     */
    KEY_IN_SETTINGS,
}

/** The protocols the app has adapters for. */
internal val SUPPORTED_PROTOCOLS: Set<ModelProtocol> =
    setOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES, ModelProtocol.ANTHROPIC_MESSAGES)

/** The [where] of the provider at [index] in [ModelSettings.providers]. */
internal fun providerAt(index: Int): String = "providers[$index]"
