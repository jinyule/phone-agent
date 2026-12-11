package dev.phoneagent.core.agent

import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Why one runtime stops, claimed once, and when stopping began, for the stop deadline
 * ([LoopConfig.stopDeadlineMs]). Stopping begins at the first cause claimed or at the scope's
 * cancellation seen by [await], whichever comes first; the moment is marked as it happens, with
 * [timeSource], so a wait that runs late is still counted from it. Safe from any thread.
 */
internal class StopClaim(
    private val timeSource: TimeSource.WithComparableMarks,
) {
    private val lock = Any()

    @Volatile
    private var cause: StopCause? = null
    private val claimed = CompletableDeferred<Unit>()
    private var began: ComparableTimeMark? = null

    /** Whether a cause was claimed (input is then ignored). */
    val stopped: Boolean get() = cause != null

    /** Claims [cause] as the reason to stop; `false` when one was claimed already. */
    fun claim(cause: StopCause): Boolean =
        synchronized(lock) {
            val first = this.cause == null
            if (first) set(cause)
            first
        }

    /**
     * The claimed cause, else [StopCause.SHUTDOWN] (the scope was cancelled, or the driver ended on
     * an exception), which it claims then.
     */
    fun finalCause(): StopCause = synchronized(lock) { cause ?: StopCause.SHUTDOWN.also(::set) }

    /**
     * Suspends until a cause was claimed. Cancelled meanwhile (the scope was), it marks that
     * moment, as it happens, as the one stopping began.
     */
    suspend fun await() {
        suspendCancellableCoroutine { waiter ->
            waiter.invokeOnCancellation { mark() }
            claimed.invokeOnCompletion { waiter.resume(Unit) }
        }
    }

    /** How long ago stopping began; it begins now when nothing marked it yet. */
    fun stoppingFor(): Duration = mark().elapsedNow()

    private fun set(cause: StopCause) {
        this.cause = cause
        mark()
        claimed.complete(Unit)
    }

    /** Marks now as the moment stopping began, unless one was marked; returns the mark. */
    private fun mark(): ComparableTimeMark = synchronized(lock) { began ?: timeSource.markNow().also { began = it } }
}
