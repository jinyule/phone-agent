package dev.phoneagent.app.task

import android.content.Context
import dev.phoneagent.app.debug.DebugRetries

/**
 * How many times the app's tasks retry a failed request: in debug builds, the count the debug model
 * configuration last saved ([DebugRetries]), `null` when it saved none (the product's default).
 * Reads a file. Release builds have their own, which never overrides.
 */
internal fun retryOverride(context: Context): Int? = DebugRetries.of(context).read()
