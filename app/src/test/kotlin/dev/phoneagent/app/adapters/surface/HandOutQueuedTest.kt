@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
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
 * block waits for io (WP14 D PR1 r1 B1): nothing moves. The cancellations before and during the
 * move are in [HelperSurfacesTest].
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
}
