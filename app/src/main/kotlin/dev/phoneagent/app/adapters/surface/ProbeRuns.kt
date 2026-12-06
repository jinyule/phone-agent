package dev.phoneagent.app.adapters.surface

import android.util.Log
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.isSameHelper
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A probe of [helper] with the service's connection [host]. */
internal class Probe(
    val helper: HelperCore,
    val host: ScreenHost,
) {
    /** Whether it was of [other] ([isSameHelper]) and of the very connection [connection]; never of no helper. */
    fun isFor(
        other: HelperCore?,
        connection: ScreenHost?,
    ): Boolean = helper.isSameHelper(other) && connection === host
}

/**
 * The probes of [HelperSurfaces], each in its own job on [scope]: at most one under
 * way. Another one cancels it without waiting for it: a Binder call it is in cannot be cut off, but
 * it no longer holds anything up. A failure other than cancellation is PROBE_FAILED naming only
 * the exception's class ([failedWith]). Not thread-safe: called under the manager's lock.
 */
internal class ProbeRuns(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val prober: SurfaceProber,
) {
    private var running: Pair<Probe, Job>? = null

    /**
     * Makes [due] the probe under way. One of the same helper and connection that has not ended is
     * kept; else the one under way, if any, is cancelled and [due], when there is one, runs in a
     * new job, which hands its result to [done].
     */
    fun follow(
        due: Probe?,
        done: suspend (Probe, SurfaceCapability) -> Unit,
    ) {
        val under = running
        val going = under?.takeIf { it.second.isActive }?.first
        if (due != null && going?.isFor(due.helper, due.host) == true) return
        under?.second?.cancel()
        running = due?.let { it to scope.launch(io) { done(it, probed(it)) } }
    }

    @Suppress("TooGenericExceptionCaught") // Helper, system and vendor code may throw anything; the probe still ends.
    private suspend fun probed(due: Probe): SurfaceCapability =
        try {
            prober.probe(due.helper, due.host)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (broken: Exception) {
            failedWith("the probe", broken)
        }
}

/**
 * PROBE_FAILED: [what] threw [broken]. Only the exception's class is in the detail; its message,
 * system or helper text, goes to logcat only.
 */
internal fun failedWith(
    what: String,
    broken: Exception,
): SurfaceCapability.Unavailable {
    Log.w(HeldDisplay.TAG, "$what threw", broken)
    return SurfaceCapability.Unavailable(SurfaceUnavailableReason.PROBE_FAILED, "$what threw ${broken.javaClass.name}")
}
