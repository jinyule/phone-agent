package dev.phoneagent.app.model.setup

import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.anthropic.AnthropicPresets
import dev.phoneagent.core.model.openai.ProviderPreset
import dev.phoneagent.core.model.openai.ProviderPresets
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/**
 * A provider the settings form offers ready-made: one of core's OpenAI-protocol presets, or the
 * Claude API. Its [id] is what profiles store in `preset`.
 */
internal sealed interface FormPreset {
    val id: String
    val displayName: String
    val protocol: ModelProtocol

    /** The official address the form starts with. */
    val baseUrl: String

    /** Whether the provider needs a key; a form for one that does not starts with no authentication. */
    val needsKey: Boolean

    /** A profile of this preset at [baseUrl]; throws [IllegalArgumentException] like [ProviderProfile]. */
    fun profile(
        id: ProviderId,
        credential: Credential,
        baseUrl: String,
    ): ProviderProfile

    /** A preset of core's OpenAI-protocol list. */
    data class OpenAi(
        val preset: ProviderPreset,
    ) : FormPreset {
        override val id: String get() = preset.id
        override val displayName: String get() = preset.displayName
        override val protocol: ModelProtocol get() = preset.protocol
        override val baseUrl: String get() = preset.baseUrl
        override val needsKey: Boolean get() = preset.needsKey

        override fun profile(
            id: ProviderId,
            credential: Credential,
            baseUrl: String,
        ): ProviderProfile = preset.profile(id, credential, baseUrl = baseUrl)
    }

    /** The Claude API ([AnthropicPresets]), with an API key. */
    data object Anthropic : FormPreset {
        override val id: String get() = AnthropicPresets.ID
        override val displayName: String get() = DISPLAY_NAME
        override val protocol: ModelProtocol get() = ModelProtocol.ANTHROPIC_MESSAGES
        override val baseUrl: String get() = AnthropicPresets.OFFICIAL_BASE_URL
        override val needsKey: Boolean get() = true

        override fun profile(
            id: ProviderId,
            credential: Credential,
            baseUrl: String,
        ): ProviderProfile = AnthropicPresets.profile(id, credential, displayName).copy(baseUrl = baseUrl)
    }

    companion object {
        /** Every preset, in the order the form offers them: OpenAI, Anthropic, then the others. */
        val ALL: List<FormPreset> =
            ProviderPresets.ALL.map(::OpenAi).let { listOf(it.first(), Anthropic) + it.drop(1) }

        /** The preset with [id], or `null`. */
        fun byId(id: String): FormPreset? = ALL.firstOrNull { it.id == id }

        /**
         * The preset whose official host [baseUrl] points at, or `null` (model-layer §4.1 step 5).
         * For the Claude API that is its one host, whatever the path: an address with `/v1` added
         * is the usual mistake, and the preset's own address fixes it.
         */
        fun matchingOfficial(baseUrl: String): FormPreset? =
            ProviderPresets.matchingOfficial(baseUrl)?.let(::OpenAi)
                ?: Anthropic.takeIf { hostOf(baseUrl) == hostOf(AnthropicPresets.OFFICIAL_BASE_URL) }
    }
}

private const val DISPLAY_NAME = "Anthropic"

/** The host of [url] in lower case, or `null` when it has none or is not a URI. */
private fun hostOf(url: String): String? =
    try {
        URI(url.trim()).host?.lowercase(Locale.ROOT)
    } catch (ignoredNotUri: URISyntaxException) {
        // No host: no preset matches.
        null
    }
