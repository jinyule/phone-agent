@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A take-back that moves nothing and leaves the app with the user (WP14 D PR1 r2 M7b): cancelled
 * while its move waits for io, or refused by the helper while the app is still on top of the main
 * display. As for a dropped hand-out ([HandOutDroppedTest]), the packages the hand-out took along
 * are forgotten, and a later take-back does not mute them on the main display.
 */
@RunWith(AndroidJUnit4::class)
class TakeBackKeptByUserTest {
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val windows = FakeHost()

    /**
     * com.mail's task 77 (with a moved-back com.inbox, com.video under it on the agent display)
     * handed over, then taken back by [takeBack], which says how it ended; then com.news handed
     * over and taken back. That, the task's mutes after the first take-back, and what the helper
     * muted in the end.
     */
    private suspend fun TestScope.keptAfter(
        takeBack: suspend (HelperSurfaces, HandoffTicket, Hooked) -> String,
    ): String {
        val source = FakeSource()
        val io = Hooked(StandardTestDispatcher(testScheduler))
        val surfaces = helperSurfaces(source, FakeDevice().apply { host = windows }, SurfaceConfig(), io)
        source.connect(helper)
        runCurrent()
        val display = surfaces.ready(task).displayId
        val held = checkNotNull(surfaces.displayOf(task))
        surfaces.started(task, "com.video")
        surfaces.started(task, "com.mail")
        held.muteMoved(77, listOf("com.inbox"))
        helper.top[display] = 77
        windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))
        val ended = takeBack(surfaces, surfaces.handToUser(task, HandoffKind.LOGIN), io)
        val kept = "$ended, on main ${helper.top[0]}, handed ${held.handed}, muted for the task ${held.mutes()}"

        surfaces.started(task, "com.news")
        helper.top[display] = 78
        windows.windows = mapOf(display to listOf(appWindow("com.news", display)))
        surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))
        return "$kept; after com.news's handoff: helper ${helper.muted}"
    }

    @Test
    fun aTakeBackCancelledWhileItsMoveWaitsForIoForgetsTheAppsPackages() =
        runTest {
            val got =
                keptAfter { surfaces, ticket, io ->
                    val caller = launch { surfaces.takeBack(ticket) }
                    io.beforeTheNextBlock = { caller.cancel() }
                    caller.join()
                    "cancelled ${caller.isCancelled}"
                }

            assertEquals("cancelled true, $KEPT", got)
        }

    @Test
    fun aTakeBackTheHelperRefusedWhileTheAppIsOnTheMainDisplayForgetsTheAppsPackages() =
        runTest {
            val got =
                keptAfter { surfaces, ticket, _ ->
                    val moves = helper.move
                    helper.move = { taskId, displayId -> taskId != 77 && moves(taskId, displayId) }
                    val ended =
                        try {
                            surfaces.takeBack(ticket)
                            "taken back"
                        } catch (refused: ScreenUnavailableException) {
                            refused.message.orEmpty()
                        }
                    helper.move = moves
                    ended
                }

            assertEquals("the helper did not move the app back to the agent display, $KEPT", got)
        }

    private fun appWindow(
        pkg: String,
        display: Int,
    ) = window(node("android.widget.FrameLayout", Rect(0, 0, WIDTH, HEIGHT), pkg), displayId = display)

    private companion object {
        const val WIDTH = 1000
        const val HEIGHT = 2000
        const val KEPT =
            "on main 77, handed null, muted for the task [com.video]; after com.news's handoff: " +
                "helper {com.video=true, com.mail=false, com.inbox=false, com.news=true}"
    }
}
