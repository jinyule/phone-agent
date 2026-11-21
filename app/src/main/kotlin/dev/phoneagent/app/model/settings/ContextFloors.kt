package dev.phoneagent.app.model.settings

import dev.phoneagent.core.agent.MIN_CONTEXT_TOKENS
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ProviderProfile
import dev.phoneagent.core.model.anthropic.AnthropicSettings

/**
 * The smallest context window [model] behind [profile] runs with, set by the server-side context
 * management its requests turn on: for Anthropic Messages one token above the highest threshold of
 * the settings its tasks and its trial send ([AnthropicSettings.defaultsFor],
 * [AnthropicSettings.smallestContextWindow]; the adapter refuses to make the model with a smaller
 * one), 1 for the other protocols. The form, "test and save" and loading all check this one rule.
 */
internal fun serverContextFloor(
    profile: ProviderProfile,
    model: ModelId,
): Long =
    if (profile.protocol == ModelProtocol.ANTHROPIC_MESSAGES) {
        AnthropicSettings.defaultsFor(profile, model).smallestContextWindow()
    } else {
        1L
    }

/**
 * The smallest context window [model] behind [profile] takes as the main model: what the agent
 * loop needs ([MIN_CONTEXT_TOKENS]) and [serverContextFloor].
 */
internal fun mainContextFloor(
    profile: ProviderProfile,
    model: ModelId,
): Long = maxOf(MIN_CONTEXT_TOKENS.toLong(), serverContextFloor(profile, model))
