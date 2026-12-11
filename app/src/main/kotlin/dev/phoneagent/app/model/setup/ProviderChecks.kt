package dev.phoneagent.app.model.setup

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.anthropic.AnthropicAdapters
import dev.phoneagent.core.model.anthropic.AnthropicProbe
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.openai.OpenAiAdapters
import dev.phoneagent.core.model.openai.ProviderProbe

/**
 * Core's "test and save" of each protocol, made for one run of [ModelSetup] on that run's
 * credentials: a run makes only the one its form's protocol uses.
 *
 * @property openAi the probe of the OpenAI protocols.
 * @property anthropic the check of Anthropic Messages.
 */
internal class ProviderChecks(
    val openAi: (CredentialResolver) -> ProviderProbe = { OpenAiAdapters(it).probe() },
    val anthropic: (CredentialResolver) -> AnthropicCheck = AnthropicCheck::of,
)

/**
 * "Test and save" of one Anthropic Messages model with the recommended settings of its endpoint,
 * as [ModelSetup] runs it: [AnthropicProbe.testAndSave] in the app, a stand-in in tests that cannot
 * reach the Claude API. [floor] is the smallest context window the model runs with: a listed
 * window below it fails the model before the trial (the probe's `contextFloor`).
 */
internal fun interface AnthropicCheck {
    suspend fun testAndSave(
        profile: ProviderProfile,
        model: ModelId,
        capabilities: ModelCapabilities,
        floor: Long,
    ): AnthropicProbeResult

    companion object {
        /** Core's probe, on an adapter of its own that gets keys from [credentials]. */
        fun of(credentials: CredentialResolver): AnthropicCheck {
            val probe = AnthropicAdapters(credentials).probe()
            return AnthropicCheck { profile, model, capabilities, floor ->
                probe.testAndSave(profile, model, capabilities, contextFloor = floor)
            }
        }
    }
}
