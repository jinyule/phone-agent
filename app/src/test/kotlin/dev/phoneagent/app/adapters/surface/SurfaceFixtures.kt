@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import dev.phoneagent.app.adapters.screen.FakeFrameQueue
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.HelperSource
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

/** The helper's connection [current] gives; [connect] changes it and tells the listeners. */
internal class FakeSource : HelperSource {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    var helper: HelperCore? = null

    /** Runs once, after the next [current] read the helper: a connection that changes just as it is read. */
    var afterNextRead: (() -> Unit)? = null

    override fun current(): HelperCore? {
        val read = helper
        afterNextRead?.let { after ->
            afterNextRead = null
            after()
        }
        return read
    }

    override fun onChange(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    fun connect(next: HelperCore?) {
        helper = next
        listeners.forEach { it() }
    }
}

/** The device besides the helper: API 36, a 1440x3120@560 main display, a connected service by default. */
internal class FakeDevice : SurfaceDevice {
    override var sdk: Int = 36
    var main = DisplayShape(1440, 3120, 560)
    var exists: (Int) -> Boolean = { true }
    override val accessibility = MutableStateFlow<ScreenHost?>(FakeHost())

    /** The connected service; setting another one is a new connection. */
    var host: ScreenHost?
        get() = accessibility.value
        set(value) {
            accessibility.value = value
        }
    val queues = ArrayList<FakeFrameQueue>()
    override var time: TimeSource = TimeSource.Monotonic

    /** The device's uptime: the test's virtual time with [helperSurfaces], else 0. */
    var uptime: () -> Long = { 0 }

    override fun uptimeMs(): Long = uptime()

    override fun mainDisplay(): DisplayShape = main

    override fun displayExists(displayId: Int): Boolean = exists(displayId)

    override fun frames(
        width: Int,
        height: Int,
    ): FrameSource = FrameSource(FakeFrameQueue().also { queues += it })
}

/**
 * [inner], whose first [hangs] probe windows are never answered (a service whose main thread is
 * stuck): a probe asking for one waits until it is cancelled.
 */
internal class StuckWindows(
    private val inner: FakeHost = FakeHost(),
    var hangs: Int = Int.MAX_VALUE,
) : ScreenHost by inner {
    override suspend fun showProbeWindow(displayId: Int): ProbeOverlay {
        if (hangs > 0) {
            hangs--
            awaitCancellation()
        }
        return inner.showProbeWindow(displayId)
    }
}

/** Queues blocks on [queued], each run after the hook that was set when it was queued. */
internal class Hooked(
    private val queued: CoroutineDispatcher,
) : CoroutineDispatcher() {
    var beforeTheNextBlock: () -> Unit = {}

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        val before = beforeTheNextBlock
        beforeTheNextBlock = {}
        queued.dispatch(context) {
            before()
            block.run()
        }
    }
}

/** A [HelperSurfaces] over [source] and [device], its clock the test's virtual time, settled. */
internal fun TestScope.helperSurfaces(
    source: HelperSource,
    device: FakeDevice,
    config: SurfaceConfig,
    io: CoroutineDispatcher,
): HelperSurfaces {
    device.time = testScheduler.timeSource
    device.uptime = { testScheduler.currentTime }
    return HelperSurfaces(source, device, backgroundScope, config, io).also { runCurrent() }
}

internal fun unavailable(
    reason: SurfaceUnavailableReason,
    detail: String,
) = SurfaceCapability.Unavailable(reason, detail)

internal fun probeFailed(detail: String) = unavailable(SurfaceUnavailableReason.PROBE_FAILED, detail)

internal suspend fun HelperSurfaces.ready(task: TaskId): SurfaceRef =
    (agentDisplay(task) as SurfaceAllocation.Ready).surface
