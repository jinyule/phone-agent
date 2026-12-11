package dev.phoneagent.app.model

import dev.phoneagent.app.model.settings.StoredModel
import dev.phoneagent.app.model.settings.StoredProvider
import dev.phoneagent.core.model.BlobSource
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.anthropic.AnthropicSettings
import dev.phoneagent.core.model.openai.OpenAiAdapters

/**
 * The adapters of every protocol the app calls, each with its own HTTP client: a stored model is
 * made by the adapter of its provider's protocol.
 */
internal class ModelAdapters(
    private val openAi: OpenAiAdapters,
    private val anthropic: AnthropicAdapters,
) {
    /** Adapters that read keys from [credentials]. */
    constructor(credentials: CredentialResolver) : this(OpenAiAdapters(credentials), AnthropicAdapters(credentials))

    /**
     * A new [model] of [provider] reading images from [blobs]. OpenAI protocols send the request
     * options the provider was saved with; Anthropic Messages sends the recommended settings for
     * this endpoint and model ([AnthropicSettings.defaultsFor]), as its "test and save" trial did.
     * Each call makes its snapshot from [provider] as it is now, so a changed endpoint gets a new
     * one (model-layer §3.3).
     *
     * Throws [IllegalArgumentException] for a provider that would not load
     * ([StoredProvider.problem]: another protocol, OpenAI options missing).
     */
    fun model(
        provider: StoredProvider,
        model: StoredModel,
        blobs: BlobSource,
    ): ChatModel {
        val profile = provider.profile
        return when (profile.protocol) {
            ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES -> {
                val wire = requireNotNull(provider.wire) { "Provider ${profile.id}: no saved request options" }
                openAi.model(profile, model.id, model.capabilities, blobs, wire)
            }

            ModelProtocol.ANTHROPIC_MESSAGES -> {
                val settings = AnthropicSettings.defaultsFor(profile, model.id)
                anthropic.model(profile, model.id, model.capabilities, blobs, settings)
            }

            ModelProtocol.EXTERNAL -> {
                throw IllegalArgumentException("Provider ${profile.id}: ${profile.protocol} has no adapter")
            }
        }
    }
}
