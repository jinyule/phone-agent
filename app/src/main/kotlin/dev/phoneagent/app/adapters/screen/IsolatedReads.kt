package dev.phoneagent.app.adapters.screen

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.TimeSource

/**
 * Where the port's reads of the display are made ([read]): in the port's own scope, not in the
 * caller's, so a caller can stop waiting for one (its timeout, the tool's budget, a stop, the late
 * phase's deadline) without waiting for a blocking accessibility call to return. Each read
 * ([ScreenObserver.capture]) holds all the blocking calls of one read of the display; what it
 * found is registered by the caller, once it has it, so a read given up registers nothing.
 *
 * At most one read runs here at a time: its place is taken by the caller before the read is
 * started and given back once the read ended, however it ended (it returned or threw, or was
 * cancelled, before it ran too); while it is taken, the next read waits for it, and that wait is
 * cancelled with its caller. A read given up is cancelled and what it found is dropped.
 * Cancelling does not end a blocking call: once cancelled, the read makes no more blocking calls
 * but those of the step it is in ([ScreenObserver.capture] checks before each call it makes into
 * the platform, but for two lookups of the system that make a few in a row; and one call may make
 * more than one request of the system inside the framework, as the query of a text field's labels
 * on API 36 does), so it ends once the call it is blocked in returns, and gives its place back
 * then. Until then no other read of this port is made; but the port's calls are no longer under
 * way, so a port of another task on the same display (`LeasedScreen`), or of another display, may
 * read alongside it on the same accessibility connection: the framework's node cache is locked
 * for each use but not kept fresh, so a node that blocked query brings back late may be cached
 * after such a read or after an event that cleared it. The look at the top window before a frame
 * ([AndroidScreen.frame]) has no check between its calls: given up, it still queries the root of
 * each app window once its window query returns, and then ends (it captures and registers
 * nothing).
 *
 * @param io dispatcher of the blocking calls ([AndroidScreen.Options.io]).
 */
internal class IsolatedReads(
    io: CoroutineDispatcher,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val running = MutableStateFlow(false)

    /** Whether [close] was called. */
    val closed: Boolean get() = !scope.isActive

    /**
     * What [block], made in the port's scope once no other read runs there, returned; it threw,
     * the same is thrown here. The place is taken here, before the read is started, after the
     * wait for the one before to end. A caller that stops waiting (cancelled, its timeout) cancels
     * the read as it is cancelled, and does not wait for it to end; a read that ends once its
     * caller was cancelled gives the caller nothing. Once the port is [closed], [block] is made in the
     * caller, as no read can be started in the port's scope any more (no call is made then:
     * the port is closed once its last call returned).
     *
     * A wait for the place, which in the port's serial calls only a read given up holds, and the
     * end of a read given up, with how long it ran, are written to logcat ([AndroidScreen.TAG]).
     *
     * A read is never made inside a read: it would wait for its own place for good. Asked for
     * inside one ([block] of any [read]), it fails at once ([IllegalStateException]).
     */
    @OptIn(ExperimentalCoroutinesApi::class) // Deferred.getCompleted, once the read completed.
    suspend fun <T> read(block: suspend () -> T): T {
        check(currentCoroutineContext()[InRead] == null) { "a read of the display is made inside another" }
        if (closed) return block()
        if (!running.compareAndSet(expect = false, update = true)) {
            Log.i(AndroidScreen.TAG, "a read waits for a read given up to end")
            while (!running.compareAndSet(expect = false, update = true)) running.first { !it }
        }
        val started = TimeSource.Monotonic.markNow()
        val givenUp = AtomicBoolean(false)
        val reading =
            scope.async(InRead()) {
                // Cancelled after it began to run, before the read: no blocking call is made.
                ensureActive()
                block()
            }
        reading.invokeOnCompletion {
            running.value = false
            if (givenUp.get()) {
                Log.i(AndroidScreen.TAG, "a read given up ended after ${started.elapsedNow().inWholeMilliseconds} ms")
            }
        }
        return suspendCancellableCoroutine { waiting ->
            // A caller stopped stops the read at once, not once the caller has its turn again:
            // the read makes no blocking call after its next check.
            waiting.invokeOnCancellation {
                givenUp.set(true)
                reading.cancel()
            }
            reading.invokeOnCompletion { cause ->
                if (cause == null) waiting.resume(reading.getCompleted()) else waiting.resumeWithException(cause)
            }
        }
    }

    /**
     * No read is started in the port's scope any more ([closed]). Called only once the port's last
     * call returned: a read still running then was given up, and so cancelled, by that call.
     * Cancelling the scope here is a fallback for a read that was not.
     */
    override fun close() {
        scope.cancel()
    }
}

/** Marks the coroutines of a read made in a port's scope ([IsolatedReads.read]). */
private class InRead : AbstractCoroutineContextElement(InRead) {
    companion object Key : CoroutineContext.Key<InRead>
}
