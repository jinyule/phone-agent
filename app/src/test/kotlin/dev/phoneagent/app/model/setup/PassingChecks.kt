package dev.phoneagent.app.model.setup

import dev.phoneagent.core.model.VerifiedCapability
import dev.phoneagent.core.model.anthropic.AnthropicProbeResult
import dev.phoneagent.core.model.anthropic.AnthropicSettings

/**
 * Checks under which every Anthropic Messages model passes without a request, and an OpenAI
 * protocol fails the test that asks for one.
 */
internal fun passingAnthropicChecks(): ProviderChecks =
    ProviderChecks(
        openAi = { error("these checks are for Anthropic Messages forms only") },
        anthropic = {
            AnthropicCheck { profile, model, capabilities, _ ->
                AnthropicProbeResult.Passed(
                    models = null,
                    capabilities = capabilities.copy(verified = capabilities.verified + VerifiedCapability.TOOL_CALL),
                    candidateListed = null,
                    settings = AnthropicSettings.defaultsFor(profile, model),
                )
            }
        },
    )
