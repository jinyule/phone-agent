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
 * A hand-out dropped by a caller off io cancelled while the helper moves the app: the app stays
 * with the user, so the packages it took along are forgotten, as if
 * the user had opened it on the main display, and a later take-back does not mute them there. The
 * task moved and its packages are one answer of the helper, from one read of the task list: the
 * windows shown are not read, a package another task on the display had in that answer
 * stays muted, and a helper that cannot tell what is on top makes the display unavailable. The
 * drop itself is in [HelperSurfacesTest].
 */
@RunWith(AndroidJUnit4::class)
class HandOutDroppedTest {
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val windows = FakeHost()
    private val reads = ReadHook(windows)

    /** [inner], counting the reads of a display's windows. */
    private class ReadHook(
        private val inner: FakeHost,
    ) : ScreenHost by inner {
        var count = 0

        override fun windowsOn(displayId: Int): List<AccessibilityWindowInfo> {
            count++
            return inner.windowsOn(displayId)
        }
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
        return caller to got
    }

    /**
     * Hands over from a caller cancelled at the move of [moved], so the hand-out is dropped; then
     * com.news's task 79 is handed over and taken back. What was moved, what the display counts as
     * muted after the drop and what the helper has muted at the end.
     */
    private suspend fun TestScope.droppedThenNews(
        surfaces: HelperSurfaces,
        display: Int,
        moved: Int,
        hook: (String) -> Unit = {},
    ): String {
        val held = checkNotNull(surfaces.displayOf(task))
        val (_, got) =
            handedOver(surfaces) { cancel ->
                helper.onCall = { call ->
                    hook(call)
                    if (call == "moveTask $moved 0") cancel()
                }
            }
        val dropped =
            "got ${got?.token}, moves ${helper.calls.filter { it.startsWith("moveTask") }}, " +
                "muted for the task ${held.mutes()}"
        surfaces.started(task, "com.news")
        helper.top[display] = 79
        helper.packagesOf[79] = listOf("com.news")
        helper.othersOn.remove(display)
        helper.unknownTop.remove(display)
        helper.incompleteOn.remove(display)
        surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))
        return "$dropped; after com.news's handoff: helper ${helper.muted}"
    }

    /**
     * com.picker's page on com.mail's task 77 on top of the agent display, which [before] may change
     * further, handed over from a caller cancelled at its move, then com.news handed over and taken
     * back, as [droppedThenNews] tells it. [afterMove] sees each helper call of the hand-out from
     * the move on, before it is answered.
     */
    private suspend fun TestScope.pickerDroppedThenNews(
        before: (display: Int) -> Unit = {},
        afterMove: (call: String, display: Int) -> Unit,
    ): String {
        val surfaces = surfaces()
        val display = surfaces.ready(task).displayId
        surfaces.started(task, "com.mail")
        surfaces.started(task, "com.picker")
        helper.top[display] = 77
        helper.packagesOf[77] = listOf("com.picker", "com.mail")
        before(display)
        var moved = false
        return droppedThenNews(surfaces, display, moved = 77) { call ->
            if (call == "moveTask 77 0") moved = true
            if (moved) afterMove(call, display)
        }
    }

    private fun show(
        display: Int,
        pkg: String,
    ) {
        windows.windows = mapOf(display to listOf(appWindow(pkg, display)))
    }

    @Test
    fun aDroppedHandOutForgetsTheAppsPackagesSoALaterTakeBackLeavesItsSoundOn() =
        runTest {
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            val held = checkNotNull(surfaces.displayOf(task))
            // com.video's task stays on the agent display under com.mail's task 77, which a spill
            // of com.inbox was moved back into.
            surfaces.started(task, "com.video")
            surfaces.started(task, "com.mail")
            held.muteMoved(77, listOf("com.inbox"))
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.mail")
            helper.othersOn[display] = setOf("com.video")
            val (_, got) = handedOver(surfaces) { cancel -> helper.onCall = { if (it == "moveTask 77 0") cancel() } }
            val dropped =
                "got ${got?.token}, 77 on ${helper.on[77]}, handed ${held.handed}, muted for the task ${held.mutes()}"

            surfaces.started(task, "com.news")
            helper.top[display] = 78
            helper.packagesOf[78] = listOf("com.news")
            surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))

            assertEquals(
                "got null, 77 on 0, handed null, muted for the task [com.video]; after com.news's handoff: " +
                    "helper {com.video=true, com.mail=false, com.inbox=false, com.news=true}",
                "$dropped; after com.news's handoff: helper ${helper.muted}",
            )
        }

    @Test
    fun aCallerCancelledWhileTheHelperSaysWhatIsOnTopMovesNothing() =
        runTest {
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.mail")

            val (caller, got) =
                handedOver(surfaces) { cancel -> helper.onCall = { if (it == "taskOnTop $display") cancel() } }

            assertEquals(
                "cancelled true, got null, moves [], on main null, muted {com.mail=true}, handed null",
                "cancelled ${caller.isCancelled}, got ${got?.token}, " +
                    "moves ${helper.calls.filter { it.startsWith("moveTask") }}, on main ${helper.top[0]}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}",
            )
        }

    @Test
    fun theWindowsShownAtTheHandOutDoNotDecideWhatIsForgotten() =
        runTest {
            // com.video's task 78 showed on top between two looks that both said 77. The
            // helper's one answer says 77 with com.mail, com.video's task under it.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.video")
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.mail")
            helper.othersOn[display] = setOf("com.video")
            show(display, "com.video")
            val before = reads.count

            val line = droppedThenNews(surfaces, display, moved = 77)

            assertEquals(
                "windows read 0; got null, moves [moveTask 77 0], muted for the task [com.video]; " +
                    "after com.news's handoff: helper {com.mail=false, com.video=true, com.news=true}",
                "windows read ${reads.count - before}; $line",
            )
        }

    @Test
    fun theHelperHasTheNewTaskOnTopWhileTheWindowsStillShowTheOldOne() =
        runTest {
            // com.mail's task 77 opened com.browser in a new task 88; the helper has 88 on top
            // while the windows are still 77's.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.browser")
            helper.top[display] = 88
            helper.packagesOf[88] = listOf("com.browser")
            helper.othersOn[display] = setOf("com.mail")
            show(display, "com.mail")

            assertEquals(
                "got null, moves [moveTask 88 0], muted for the task [com.mail]; " +
                    "after com.news's handoff: helper {com.mail=true, com.browser=false, com.news=true}",
                droppedThenNews(surfaces, display, moved = 88),
            )
        }

    @Test
    fun theTaskOnTopWhenTheHelperReadsIsTheOneMovedWithItsPackages() =
        runTest {
            // 77 on top before and after, com.video's 78 only as the hand-out reads the list; the
            // task in its answer is the one moved, with its own packages.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.video")
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.mail")
            helper.packagesOf[78] = listOf("com.video")
            show(display, "com.mail")
            var read = false

            val line =
                droppedThenNews(surfaces, display, moved = 78) { call ->
                    if (call == "taskOnTop $display" && !read) {
                        read = true
                        helper.top[display] = 78
                        helper.othersOn[display] = setOf("com.mail")
                    }
                    if (call == "moveTask 78 0") helper.top[display] = 77
                }

            assertEquals(
                "got null, moves [moveTask 78 0], muted for the task [com.mail]; " +
                    "after com.news's handoff: helper {com.mail=true, com.video=false, com.news=true}",
                line,
            )
        }

    @Test
    fun aPageOfAnotherPackageOnTopOfTheTaskGoesWithIt() =
        runTest {
            // A com.picker page on top of com.mail's task 77; both packages are the task's in
            // the helper's answer.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.picker")
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.picker", "com.mail")
            show(display, "com.mail")

            assertEquals(
                "got null, moves [moveTask 77 0], muted for the task []; " +
                    "after com.news's handoff: helper {com.mail=false, com.picker=false, com.news=true}",
                droppedThenNews(surfaces, display, moved = 77),
            )
        }

    @Test
    fun aPackageAnotherTaskOnTheDisplayHadStaysMuted() =
        runTest {
            // Task 77 is com.picker's page on com.mail's task, com.inbox and com.video were muted
            // when it was moved back here; another task on the display has com.mail and com.video.
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            val held = checkNotNull(surfaces.displayOf(task))
            surfaces.started(task, "com.mail")
            surfaces.started(task, "com.picker")
            held.muteMoved(77, listOf("com.inbox", "com.video"))
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.picker", "com.mail")
            helper.othersOn[display] = setOf("com.mail", "com.video")

            assertEquals(
                "got null, moves [moveTask 77 0], muted for the task [com.mail, com.video]; " +
                    "after com.news's handoff: helper " +
                    "{com.mail=true, com.picker=false, com.inbox=false, com.video=true, com.news=true}",
                droppedThenNews(surfaces, display, moved = 77),
            )
        }

    @Test
    fun aHandOutWhoseTopTheHelperCannotTellMovesNothing() =
        runTest {
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            helper.unknownTop += display

            val got =
                try {
                    "handed out ${surfaces.handToUser(task, HandoffKind.LOGIN).token}"
                } catch (unavailable: ScreenUnavailableException) {
                    "unavailable: ${unavailable.message}"
                }

            assertEquals(
                "unavailable: the helper cannot tell which app is on the agent display; " +
                    "moves [], muted {com.mail=true}, handed null",
                "$got; moves ${helper.calls.filter { it.startsWith("moveTask") }}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}",
            )
        }

    @Test
    fun aHandOutWhoseLookAtTheTaskOnTopIsNotAnsweredMovesNothing() =
        runTest {
            val surfaces = surfaces()
            val display = surfaces.ready(task).displayId
            surfaces.started(task, "com.mail")
            helper.top[display] = 77
            helper.packagesOf[77] = listOf("com.mail")
            helper.onCall = { call ->
                if (call == "taskOnTop $display") {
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
                "unavailable: taskOnTop $display: the helper is gone; moves [], muted {com.mail=true}, handed null",
                "$got; moves ${helper.calls.filter { it.startsWith("moveTask") }}, " +
                    "muted ${helper.muted}, handed ${surfaces.displayOf(task)?.handed}",
            )
        }

    @Test
    fun aPackageATaskLeftOnTheDisplayUsesWhenTheHandOutIsDroppedStaysMuted() =
        runTest {
            // As 77 is moved out, task 76 comes to the top of the agent display with a page of
            // com.mail: what the hand-out read before the move did not have it.
            val got =
                pickerDroppedThenNews { call, display ->
                    if (call == "moveTask 77 0") {
                        helper.top[display] = 76
                        helper.packagesOf[76] = listOf("com.mail")
                    }
                }

            assertEquals(
                "got null, moves [moveTask 77 0], muted for the task [com.mail]; " +
                    "after com.news's handoff: helper {com.mail=true, com.picker=false, com.news=true}",
                got,
            )
        }

    @Test
    fun aPackageOnlyATaskUnderTheTopOneUsesWhenTheHandOutIsDroppedStaysMuted() =
        runTest {
            // As 77 is moved out, com.video's 76 comes to the top of the agent display, and a task
            // under it has a page of com.mail: only the display's other tasks in that read have it.
            val got =
                pickerDroppedThenNews { call, display ->
                    if (call == "moveTask 77 0") {
                        helper.top[display] = 76
                        helper.packagesOf[76] = listOf("com.video")
                        helper.othersOn[display] = setOf("com.mail")
                    }
                }

            assertEquals(
                "got null, moves [moveTask 77 0], muted for the task [com.mail]; " +
                    "after com.news's handoff: helper {com.mail=true, com.picker=false, com.news=true}",
                got,
            )
        }

    @Test
    fun aDroppedHandOutAfterWhichTheHelperCannotTellTheDisplaysTasksForgetsNothing() =
        runTest {
            val got =
                pickerDroppedThenNews { call, display ->
                    if (call == "moveTask 77 0") helper.unknownTop += display
                }

            assertEquals(DROPPED_KEPT_ALL, got)
        }

    @Test
    fun aDroppedHandOutWhoseLookAtTheDisplaysTasksIsNotAnsweredForgetsNothing() =
        runTest {
            val got =
                pickerDroppedThenNews { call, display ->
                    if (call == "taskOnTop $display") {
                        throw HelperCallException("$call: the helper is gone", IllegalStateException("gone"))
                    }
                }

            assertEquals(DROPPED_KEPT_ALL, got)
        }

    @Test
    fun aDroppedHandOutWhileATaskOnTheDisplayCannotBeReadForgetsNothing() =
        runTest {
            // Task 76, under 77, is one whose activities the system does not report: it may use
            // com.mail or com.picker. As 77 is moved out, 76 comes to the top.
            val got =
                pickerDroppedThenNews(before = { display -> helper.incompleteOn += display }) { call, display ->
                    if (call == "moveTask 77 0") helper.top[display] = 76
                }

            assertEquals(DROPPED_KEPT_ALL, got)
        }

    private fun appWindow(
        pkg: String,
        display: Int,
    ) = window(node("android.widget.FrameLayout", Rect(0, 0, WIDTH, HEIGHT), pkg), displayId = display)

    private companion object {
        const val WIDTH = 1000
        const val HEIGHT = 2000

        /** What [pickerDroppedThenNews] tells when nothing is forgotten: both muted again in the end. */
        const val DROPPED_KEPT_ALL =
            "got null, moves [moveTask 77 0], muted for the task [com.mail, com.picker]; " +
                "after com.news's handoff: helper {com.mail=true, com.picker=true, com.news=true}"
    }
}
