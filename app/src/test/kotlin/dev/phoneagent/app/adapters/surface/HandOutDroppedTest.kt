@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A hand-out dropped by a caller off io cancelled while the helper moves the app (WP14 D PR1 r2
 * M7, wp04 N3): the app stays with the user, so the packages it took along are forgotten, as if
 * the user had opened it on the main display, and a later take-back does not mute them there. The
 * top window the packages are read from is read before the surfaces' lock is taken: a caller
 * cancelled meanwhile moves nothing, and a release asked for meanwhile does not wait for it. A
 * package read on another task than the one moved does not go with it (r3 T3), and a helper that
 * does not say which task that is makes the display unavailable. The drop itself is in
 * [HelperSurfacesTest].
 */
@RunWith(AndroidJUnit4::class)
class HandOutDroppedTest {
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val windows = FakeHost()
    private val reads = ReadHook(windows)

    /** [inner], with [during] run as each read of a display's windows ends. */
    private class ReadHook(
        private val inner: FakeHost,
    ) : ScreenHost by inner {
        var during: () -> Unit = {}

        override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> =
            inner.windowsOn(displayId).also { during() }
    }

    private fun TestScope.surfaces(config: SurfaceConfig = SurfaceConfig()): HelperSurfaces {
        val source = FakeSource()
        val device = FakeDevice().apply { host = reads }
        return helperSurfaces(source, device, config, StandardTestDispatcher(testScheduler)).also {
            source.connect(helper)
            runCurrent()
        }
    }

    /** [surfaces] handing over [task]'s app from a caller off io, whose cancellation [at] sets where to run. */
    private suspend fun TestScope.handedOver(
        surfaces: HelperSurfaces,
        at: (cancel: () -> Unit) -> Unit,
    ): Pair<Job, HandoffTicket?> {
        lateinit var caller: Job
        var got: HandoffTicket? = null
        at { caller.cancel() }
        caller = launch { got = surfaces.handToUser(task, HandoffKind.LOGIN) }
        caller.join()
        helper.onCall = {}
        reads.during = {}
        return caller to got
    }

    @Test
    fun aDroppedHandOutForgetsTheAppsPackagesSoALaterTakeBackLeavesItsSoundOn() =
        runTest {
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            val held = checkNotNull(surfaces.displayOf(task))
            // com.video stays on the agent display under com.mail's task 77, which a spill of
            // com.inbox was moved back into.
            surfaces.started(task, "com.video")
            surfaces.started(task, "com.mail")
            held.muteMoved(77, listOf("com.inbox"))
            helper.top[display] = 77
            windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))
            val (_, got) = handedOver(surfaces) { cancel -> helper.onCall = { if (it == "moveTask 77 0") cancel() } }
            val dropped =
                "got ${got?.token}, 77 on ${helper.on[77]}, handed ${held.handed}, muted for the task ${held.mutes()}"

            surfaces.started(task, "com.news")
            helper.top[display] = 78
            windows.windows = mapOf(display to listOf(appWindow("com.news", display)))
            surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))

            assertEquals(
                "got null, 77 on 0, handed null, muted for the task [com.video]; after com.news's handoff: " +
                    "helper {com.video=true, com.mail=false, com.inbox=false, com.news=true}",
                "$dropped; after com.news's handoff: helper ${helper.muted}",
            )
        }

    @Test
    fun aCallerCancelledWhileTheTopWindowIsReadMovesNothing() =
        runTest {
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))

            val (caller, got) = handedOver(surfaces) { cancel -> reads.during = cancel }

            assertEquals(
                "cancelled true, got null, moves [], on main null, muted {com.mail=true}, handed null",
                "cancelled ${caller.isCancelled}, got ${got?.token}, " +
                    "moves ${helper.calls.filter { it.startsWith("moveTask") }}, on main ${helper.top[0]}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}",
            )
        }

    @Test
    fun theTopWindowIsReadWithoutHoldingTheSurfacesLock() =
        runTest {
            val surfaces = surfaces(SurfaceConfig(maxDisplays = 2))
            val display = surfaces.ready(task).displayId
            val second = surfaces.ready(TaskId("t2")).displayId
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))
            // Another task's display is released while the window is read: it does not wait for the hand-out.
            reads.during = {
                reads.during = {}
                launch { surfaces.release(TaskId("t2")) }
            }
            val before = helper.calls.size

            surfaces.handToUser(task, HandoffKind.LOGIN)

            val order =
                helper.calls
                    .drop(
                        before,
                    ).filter { it.startsWith("releaseDisplay") || it.startsWith("moveTask") }
            assertEquals(listOf("releaseDisplay $second", "moveTask 77 0"), order)
        }

    @Test
    fun aPackageReadOnATaskThatLeftTheTopIsNotForgottenWithTheTaskMoved() =
        runTest {
            // WP14 D PR1 r3 T3 (Codex B3): read on com.mail's task 77, then com.video's task 78 is
            // on top and is the one moved; the hand-out is dropped, com.mail stays on the agent display.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            val held = checkNotNull(surfaces.displayOf(task))
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.video")
            helper.top[display] = 77
            windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))
            reads.during = {
                reads.during = {}
                helper.top[display] = 78
                windows.windows = mapOf(display to listOf(appWindow("com.video", display)))
            }
            val (_, got) = handedOver(surfaces) { cancel -> helper.onCall = { if (it == "moveTask 78 0") cancel() } }
            val dropped = "got ${got?.token}, on main ${helper.top[0]}, muted for the task ${held.mutes()}"

            surfaces.started(task, "com.news")
            helper.top[display] = 79
            windows.windows = mapOf(display to listOf(appWindow("com.news", display)))
            surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))

            assertEquals(
                "got null, on main 78, muted for the task [com.mail, com.video]; after com.news's handoff: " +
                    "helper {com.mail=true, com.video=true, com.news=true}",
                "$dropped; after com.news's handoff: helper ${helper.muted}",
            )
        }

    @Test
    fun aPackageReadBeforeTheAppOpenedANewTaskIsNotForgottenWithThatTask() =
        runTest {
            // WP14 D PR1 r3 T3 (wp04 R1): read on com.mail's task 77, which then opens com.browser
            // in a new task 88; 88 is moved and the hand-out dropped, 77 stays on the agent display.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            val held = checkNotNull(surfaces.displayOf(task))
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))
            reads.during = {
                reads.during = {}
                surfaces.started(task, "com.browser")
                helper.top[display] = 88
            }
            val (_, got) = handedOver(surfaces) { cancel -> helper.onCall = { if (it == "moveTask 88 0") cancel() } }
            val dropped =
                "got ${got?.token}, moves ${helper.calls.filter { it.startsWith("moveTask") }}, " +
                    "muted for the task ${held.mutes()}"

            surfaces.shownOnMain("com.browser")
            surfaces.started(task, "com.news")
            helper.top[display] = 78
            windows.windows = mapOf(display to listOf(appWindow("com.news", display)))
            surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))

            assertEquals(
                "got null, moves [moveTask 88 0], muted for the task [com.mail, com.browser]; after com.news's " +
                    "handoff: helper {com.mail=true, com.browser=false, com.news=true}, " +
                    "muted for the task [com.mail, com.news]",
                "$dropped; after com.news's handoff: helper ${helper.muted}, muted for the task ${held.mutes()}",
            )
        }

    @Test
    fun aHandOutWhoseLookAtTheTaskOnTopBeforeTheLockIsNotAnsweredMovesNothing() =
        runTest {
            // WP14 D PR1 r3 T3: the helper call the read before the lock adds fails as the one in
            // the hand-out does: the display is unavailable, and nothing moved.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            windows.windows = mapOf(display to listOf(appWindow("com.mail", display)))
            var looks = 0
            helper.onCall = { call ->
                if (call == "topTask $display" && ++looks == 1) {
                    throw HelperCallException("$call: the helper is gone", IllegalStateException("gone"))
                }
            }

            val got =
                try {
                    "handed out ${surfaces.handToUser(task, HandoffKind.LOGIN).token}"
                } catch (unavailable: ScreenUnavailableException) {
                    "unavailable: ${unavailable.message}"
                }

            assertEquals(
                "unavailable: topTask $display: the helper is gone; " +
                    "looks 1, moves [], muted {com.mail=true}, handed null",
                "$got; looks $looks, moves ${helper.calls.filter { it.startsWith("moveTask") }}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}",
            )
        }

    private fun appWindow(
        pkg: String,
        display: Int,
    ) = window(node("android.widget.FrameLayout", Rect(0, 0, WIDTH, HEIGHT), pkg), displayId = display)

    private companion object {
        const val WIDTH = 1000
        const val HEIGHT = 2000
    }
}
