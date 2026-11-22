package dev.phoneagent.app.task

import android.content.Context

/**
 * [models] (what a task reads of the saved settings) and how many times the task retries a failed
 * request: in release builds always `null`, the product's default. Debug builds have their own,
 * which reads what the debug model configuration saved with the settings; this one takes [context]
 * only to have the same signature.
 */
@Suppress("UnusedParameter")
internal suspend fun <T> withRetryOverride(
    context: Context,
    models: suspend () -> T,
): Pair<T, Int?> = models() to null
