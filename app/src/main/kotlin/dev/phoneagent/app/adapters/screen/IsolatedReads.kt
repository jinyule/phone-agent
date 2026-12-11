package dev.phoneagent.app.adapters.screen

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where the second read of a late phase ([lateRead]) is made: in the port's own scope, not in the
 * action's, so the action can stop waiting for it (at its deadline, or when it is stopped) without
 * waiting for a blocking accessibility call to return. At most one read runs here at a time: its
 * place is taken by the caller before the read is started and given back once the read ended,
 * however it ended (it returned or threw, or was cancelled, before it ran too); while it is taken,
 * no other read is started ([unavailable]). A read given up is cancelled and what it found is
 * dropped. Cancelling does not end a blocking call: once cancelled, the read makes no more
 * blocking calls but those of the step it is in ([ScreenObserver.capture] checks before each
 * call it makes into the platform, but for two lookups of the system that make a few in a row;
 * and one call may make more than one request of the system inside the framework, as the query
 * of a text field's labels on API 36 does), so it ends once the call it is blocked in returns,
 * and gives its place back then. Until then, no other read is started, and the read may go on
 * using the accessibility connection alongside the port's next reads: the
 * framework's node cache is locked for each use but not kept fresh, so a node that blocked
 * query brings back late may be cached after a newer read or an event that cleared it.
 *
 * @param io dispatcher of the blocking calls ([AndroidScreen.Options.io]).
 */
internal class IsolatedReads(
    io: CoroutineDispatcher,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val running = AtomicBoolean()

    /** Whether [close] was called. */
    val closed: Boolean get() = !scope.isActive

    /**
     * Why no second read can be made now, for the log: the port is closed, or a read given up has
     * not ended; `null` when one can.
     */
    val unavailable: String?
        get() =
            when {
                closed -> "the port is closed"
                running.get() -> "an abandoned read is still running"
                else -> null
            }

    /**
     * What [capture], made in the port's scope, found; `null` when no read was started, as one has
     * not ended. The place is taken here, before the read is started. A caller that stops waiting
     * (cancelled, its timeout) cancels the read and does not wait for it to end; what it throws in
     * time is thrown here.
     */
    suspend fun captured(capture: suspend () -> Capture): Capture? {
        if (!running.compareAndSet(false, true)) return null
        val reading =
            scope.async {
                // Cancelled after it began to run, before the read: no blocking call is made.
                ensureActive()
                capture()
            }
        reading.invokeOnCompletion { running.set(false) }
        try {
            return reading.await()
        } finally {
            reading.cancel()
        }
    }

    /**
     * No read is started any more ([closed]). Called only once the port's last call returned: a
     * read still running then was given up, and so cancelled, by that call. Cancelling the scope
     * here is a fallback for a read that was not.
     */
    override fun close() {
        scope.cancel()
    }
}
