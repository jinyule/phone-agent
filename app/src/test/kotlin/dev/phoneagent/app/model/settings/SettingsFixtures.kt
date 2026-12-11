package dev.phoneagent.app.model.settings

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
import java.io.File

/** Valid settings to start tests from. */
internal object SettingsFixtures {
    val REF = SecretRef("api-key/deepseek/0a1b2c3d")
    val DEEPSEEK: ProviderId = ProviderId("deepseek")
    val MAIN = ModelId("deepseek-chat")
    val SMALL = ModelId("deepseek-small")
    val SEEING = ModelId("deepseek-vl")

    val verified =
        ModelCapabilities(
            tools = true,
            vision = false,
            contextTokens = 64_000,
            verified = setOf(VerifiedCapability.TOOL_CALL),
        )

    val profile: ProviderProfile = ProviderPresets.DEEPSEEK.profile(DEEPSEEK, Credential.ApiKey(REF))

    fun provider(
        profile: ProviderProfile = this.profile,
        models: List<StoredModel> =
            listOf(
                StoredModel(MAIN, verified),
                StoredModel(SMALL, verified),
                StoredModel(SEEING, verified.copy(vision = true)),
            ),
        wire: WireOptions = WireOptions.defaultsFor(profile),
    ) = StoredProvider(profile, wire, models)

    fun settings(
        providers: List<StoredProvider> = listOf(provider()),
        roles: Map<ModelRole, RoleBinding> = mapOf(ModelRole.MAIN to RoleBinding(DEEPSEEK, MAIN)),
    ) = ModelSettings(providers = providers, roles = roles)

    /** A custom Chat Completions provider without a key. */
    val local: ProviderProfile =
        ProviderProfile(
            id = ProviderId("custom"),
            displayName = "192.168.1.5",
            protocol = ModelProtocol.OPENAI_CHAT_COMPLETIONS,
            baseUrl = "http://192.168.1.5:11434/v1",
            credential = Credential.None,
        )

    val CLAUDE_REF = SecretRef("api-key/anthropic/0a1b2c3d")
    val CLAUDE: ProviderId = ProviderId(AnthropicPresets.ID)
    val OPUS: ModelId = AnthropicPresets.MAIN_MODEL
    val HAIKU: ModelId = AnthropicPresets.LIGHT_MODEL

    /** The Anthropic preset on the Claude API, with a key. */
    val claude: ProviderProfile = AnthropicPresets.profile(CLAUDE, Credential.ApiKey(CLAUDE_REF))

    /** A custom Anthropic Messages gateway on loopback without a key. */
    val gateway: ProviderProfile =
        ProviderProfile(
            id = ProviderId("custom"),
            displayName = "127.0.0.1",
            protocol = ModelProtocol.ANTHROPIC_MESSAGES,
            baseUrl = "http://127.0.0.1:3425",
            credential = Credential.None,
        )

    /** [id] as "test and save" stores a model the Anthropic preset knows, with a window of [tokens]. */
    fun claudeModel(
        id: ModelId,
        tokens: Int = 1_000_000,
    ): StoredModel =
        StoredModel(
            id,
            checkNotNull(AnthropicPresets.capabilities(id)).copy(
                contextTokens = tokens,
                verified = setOf(VerifiedCapability.TOOL_CALL),
            ),
        )

    /** Settings with one Anthropic Messages provider, [profile], serving [models]; [OPUS] is the main model. */
    fun anthropic(
        profile: ProviderProfile = claude,
        models: List<StoredModel> = listOf(claudeModel(OPUS), claudeModel(HAIKU)),
        roles: Map<ModelRole, RoleBinding> = mapOf(ModelRole.MAIN to RoleBinding(profile.id, OPUS)),
    ): ModelSettings = ModelSettings(providers = listOf(StoredProvider(profile, null, models)), roles = roles)

    /** Makes [file] hold [text] that this process cannot read (checked: a run as root fails here, loudly). */
    fun unreadable(
        file: File,
        text: String,
    ) {
        file.writeText(text)
        check(file.setReadable(false, false) && !file.canRead()) { "read permission is not enforced here" }
    }

    /** Puts an empty directory where [file] should be. */
    fun directoryAt(file: File) {
        check(file.mkdir()) { "no directory made" }
    }
}
