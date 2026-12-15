package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.UiAction

/**
 * [port] with each of its calls under its display's lease in [leases]: a call made while another
 * call on that display is under way, through this port or any other, is refused at once with
 * [ScreenUnavailableException] and does not reach the device. On an agent display the task's
 * [taskLease] also excludes its handoff moves, even while they touch the main display.
 *
 * The model is told what it is told for any surface that cannot be used right now (the runtime
 * withholds the reason). A refused act or launch is recorded like one on any unavailable surface,
 * failed with an unknown effect, although it did nothing. Screen calls in one run do not overlap
 * ([ScreenPort]). A screen call of a run given up at its stop deadline still holds its leases
 * until it returns. A read of
 * the display is not held by the lease: [AndroidScreen] makes it off the call ([IsolatedReads]),
 * so a call stopped while one of the read's blocking calls has not returned gives its lease back
 * at once, and the read goes on until that call returns, registering nothing. A port of another
 * task on the display may then read alongside it; the same port's next read waits for it.
 */
internal class LeasedScreen(
    /** The port whose calls are leased. */
    val port: ScreenPort,
    private val leases: SurfaceLeases,
    private val taskLease: TaskLeases.Lease? = null,
) : ScreenPort,
    AutoCloseable {
    override val surface: SurfaceRef get() = port.surface

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot = leased { port.snapshot(options) }

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome = leased { port.act(action, on, judged, check) }

    override suspend fun staleBeforeCheck(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
    ): ActionOutcome.StaleReason? = leased { port.staleBeforeCheck(action, on, judged) }

    override suspend fun launch(target: LaunchTarget): ActionOutcome = leased { port.launch(target) }

    override suspend fun frame(
        maxEdge: Int,
        som: Boolean,
    ): Frame? = leased { port.frame(maxEdge, som) }

    override suspend fun awaitChange(timeoutMs: Long): Boolean = leased { port.awaitChange(timeoutMs) }

    /** Closes [port] when it is [AutoCloseable] (not under the lease: it does not touch the device). */
    override fun close() {
        (port as? AutoCloseable)?.close()
    }

    private inline fun <T> leased(call: () -> T): T {
        val task = taskLease ?: return onDisplay(call)
        return task.use { onDisplay(call) }
    }

    /** Runs [call] under the display's lease; refused while another call holds it. */
    private inline fun <T> onDisplay(call: () -> T): T {
        val display = port.surface.displayId
        if (!leases.take(display)) throw ScreenUnavailableException("display $display is in use by another call")
        try {
            return call()
        } finally {
            leases.give(display)
        }
    }
}
