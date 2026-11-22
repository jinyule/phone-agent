package dev.phoneagent.app.task

import android.content.Context
import dev.phoneagent.app.debug.DebugRetries

/**
 * [models] (what a task reads of the saved settings) and how many times the task retries a failed
 * request, as one generation: in debug builds, the count the debug model configuration saved with
 * those settings ([DebugRetries.withCount]), `null` when it saved none (the product's default).
 * Waits while a debug request runs; reads a file. Release builds have their own, which never
 * overrides.
 */
internal suspend fun <T> withRetryOverride(
    context: Context,
    models: suspend () -> T,
): Pair<T, Int?> = DebugRetries.of(context).withCount(models)
