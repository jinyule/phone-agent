package dev.phoneagent.eval.device

import dev.phoneagent.core.ExcludeFromCoverage

/** Where a batch registers what runs when the JVM shuts down. */
internal fun interface ShutdownHooks {
    /** Registers [hook] to run when the JVM shuts down; closing what it returns unregisters it. */
    fun add(hook: () -> Unit): AutoCloseable
}

/**
 * The JVM's own shutdown hooks ([Runtime.addShutdownHook]). Closing a registration once the JVM is
 * shutting down unregisters nothing: the hook runs anyway.
 */
@ExcludeFromCoverage(reason = "unregistering fails only while the JVM shuts down, which a test JVM cannot do")
internal object JvmShutdownHooks : ShutdownHooks {
    override fun add(hook: () -> Unit): AutoCloseable {
        val registered = Thread(hook, "eval-shutdown")
        Runtime.getRuntime().addShutdownHook(registered)
        return AutoCloseable { unregister(registered) }
    }

    private fun unregister(hook: Thread) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (ignoredShuttingDown: IllegalStateException) {
            // The JVM is shutting down: the hook runs, and finds the teardown claimed.
        }
    }
}
