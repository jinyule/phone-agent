package dev.phoneagent.app.task

import android.content.Context
import dev.phoneagent.app.debug.DebugRetries
import dev.phoneagent.app.model.settings.ModelSettings

/**
 * [models] (what a task reads of the saved settings, which are [settingsOf] them) and how many times
 * the task retries a failed request, as one generation: in debug builds, the count the debug model
 * configuration saved with exactly those settings ([DebugRetries.withCount]), `null` when it saved
 * none for them (the product's default). Waits while a debug request runs; reads a file. Release
 * builds have their own, which never overrides.
 */
internal suspend fun <T> withRetryOverride(
    context: Context,
    models: suspend () -> T,
    settingsOf: (T) -> ModelSettings,
): Pair<T, Int?> = DebugRetries.of(context).withCount(models, settingsOf)
