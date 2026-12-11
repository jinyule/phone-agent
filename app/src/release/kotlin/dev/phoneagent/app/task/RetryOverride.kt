package dev.phoneagent.app.task

import android.content.Context
import dev.phoneagent.app.model.settings.ModelSettings

/**
 * [models] (what a task reads of the saved settings) and how many times the task retries a failed
 * request: in release builds always `null`, the product's default. Debug builds have their own,
 * which reads what the debug model configuration saved with the settings ([settingsOf] the models);
 * this one takes [context] and [settingsOf] only to have the same signature.
 */
@Suppress("UnusedParameter")
internal suspend fun <T> withRetryOverride(
    context: Context,
    models: suspend () -> T,
    settingsOf: (T) -> ModelSettings,
): Pair<T, Int?> = models() to null
