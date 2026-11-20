@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.CoroutineContext

/**
 * A hand-out whose caller is cancelled after the helper said which app is on top, while the move's
 * block waits for io (WP14 D PR1 r1 B1), and a take-back cancelled while its move waits for io
 * (r2 M5): nothing moves. The cancellations before and during the moves are in
 * [HelperSurfacesTest] and [TakeBackTest].
 */
@RunWith(AndroidJUnit4::class)
class HandOutQueuedTest {
    /** Queues blocks on [queued], each run after the hook that was set when it was queued. */
    private class Hooked(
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

    @Test
    fun aCallerCancelledWhileTheMoveWaitsForIoMovesNothing() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val task = TaskId("t1")
            val source = FakeSource()
            val io = Hooked(StandardTestDispatcher(testScheduler))
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            source.connect(helper)
            runCurrent()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77
            var got: HandoffTicket? = null
            lateinit var caller: Job
            // The caller is not on io: the move's block is queued there once the top is known.
            helper.onCall = { if (it == "topTask ${display.displayId}") io.beforeTheNextBlock = { caller.cancel() } }
            caller = launch { got = surfaces.handToUser(task, HandoffKind.LOGIN) }
            caller.join()

            assertEquals(
                "cancelled true, got null, moves [], on main null, muted {com.mail=true}, handed null",
                "cancelled ${caller.isCancelled}, got ${got?.token}, " +
                    "moves ${helper.calls.filter { it.startsWith("moveTask") }}, on main ${helper.top[0]}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}",
            )
        }

    @Test
    fun aTakeBackCancelledWhileTheMoveWaitsForIoLeavesTheAppWithTheUserAndClosesTheHandoff() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val task = TaskId("t1")
            val source = FakeSource()
            val io = Hooked(StandardTestDispatcher(testScheduler))
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            source.connect(helper)
            runCurrent()
            val display = surfaces.ready(task)
            surfaces.started(task, "com.mail")
            helper.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            val before = helper.calls.size
            // Not on io: the move back's block is queued there; the caller is cancelled before it runs.
            val caller = launch { surfaces.takeBack(ticket) }
            io.beforeTheNextBlock = { caller.cancel() }
            caller.join()
            val again =
                try {
                    surfaces.takeBack(ticket)
                    "taken back"
                } catch (closed: ScreenUnavailableException) {
                    closed.message
                }

            assertEquals(
                "cancelled true, calls [], on main 77, muted {com.mail=false}, handed null, again $NOT_OPEN",
                "cancelled ${caller.isCancelled}, calls ${helper.calls.drop(before)}, on main ${helper.top[0]}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}, again $again",
            )
        }

    private companion object {
        const val NOT_OPEN = "this handoff is not open: taken back already, or not this task's"
    }
}
