package dev.phoneagent.app.task

import android.content.Context

/**
 * How many times the app's tasks retry a failed request: in release builds always `null`, the
 * product's default. Debug builds have their own, which reads what the debug model configuration
 * saved; this one takes [context] only to have the same signature.
 */
@Suppress("FunctionOnlyReturningConstant", "UnusedParameter")
internal fun retryOverride(context: Context): Int? = null
