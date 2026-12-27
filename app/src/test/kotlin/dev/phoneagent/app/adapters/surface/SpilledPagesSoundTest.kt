@file:OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy, currentTime

package dev.phoneagent.app.adapters.surface

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.HOME_PACKAGE
import dev.phoneagent.app.adapters.screen.OWN
import dev.phoneagent.app.adapters.screen.ScreenSystem
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A task that spills and shows pages of several apps, one after another, before it is moved back:
 * all of them stay silent on the agent display, once the windows they showed on the main display
 * are looked at too ([SpillWatch] and [MainDisplaySounds] over one [HelperSurfaces]), but for an
 * app whose pages the task closed again before the move: it is left as it was.
 */
@RunWith(AndroidJUnit4::class)
class SpilledPagesSoundTest {
    private val host = FakeHost()
    private val helper = FakeHelperCore()
    private val task = TaskId("t1")

    /** The app the spilling tasks were started as, `null` when the helper does not know it. */
    private var base: String? = LINK

    /**
     * What is muted a while after an action during which tasks started as [base] showed [pages] on
     * the main display, 100 ms apart, the last one [lastAfterMs] after the one before; [MAIL] was
     * muted for the agent before. A page is "task|package/activity": the task is [SPILLED] when
     * left out, the package or the activity is not known when left out.
     */
    private suspend fun TestScope.mutedAfterTheSpillOf(
        vararg pages: String,
        lastAfterMs: Long = 100,
    ): Map<String, Boolean> {
        val io = StandardTestDispatcher(testScheduler)
        val source = FakeSource()
        val surfaces = helperSurfaces(source, FakeDevice().also { it.host = host }, SurfaceConfig(), io)
        source.connect(helper)
        runCurrent()
        surfaces.ready(task)
        surfaces.started(task, MAIL)
        advanceTimeBy(1_000)
        val held = checkNotNull(surfaces.displayOf(task))
        val inner = FakeAgentPort(held.displayId)
        val showing =
            object : ScreenPort by inner {
                override suspend fun act(
                    action: UiAction,
                    on: SnapshotId?,
                    judged: SnapshotId?,
                    check: ActionCheck,
                ): ActionOutcome {
                    pages.forEachIndexed { index, page ->
                        delay(if (index == pages.lastIndex) lastAfterMs else 100)
                        shows(page)
                    }
                    delay(100)
                    return inner.act(action, on, judged, check)
                }
            }
        val system =
            object : ScreenSystem by TestSystem() {
                override fun uptimeMs(): Long = currentTime
            }
        val watch = SpillWatch(showing, held, { host }, system, SpillWatch.Options(io = io))

        watch.act(UiAction.Tap(Target.Point(500, 500)), null, judged = null)
        advanceTimeBy(2 * SurfaceConfig().spillWindowMs)
        runCurrent()

        assertEquals("moved back", held.displayId, helper.on[SPILLED])
        return helper.muted
    }

    /** [page] comes up in its task: the helper's arrival, as it records one, and the window's event. */
    private fun TestScope.shows(page: String) {
        val taskId = page.substringBefore('|', "$SPILLED").toInt()
        val name = page.substringAfter('|')
        val packageName = name.substringBefore('/').ifEmpty { null }
        val shownBefore = helper.arrivals.any { it.taskId == taskId }
        val topBefore = helper.top.put(FakeHelperCore.MAIN_DISPLAY, taskId)
        helper.arrivals +=
            MainArrival(
                taskId,
                packageName,
                userId = 0,
                at = currentTime,
                from = if (shownBefore) SpillJudge.MAIN else SpillJudge.NEW,
                sameTask = taskId == topBefore,
                standard = true,
                now = SpillJudge.MAIN,
                seq = 0,
                basePackage = base,
                activity = name.substringAfter('/', "").ifEmpty { null },
            )
        val type = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        check(host.flow.tryEmit(A11yEvent(SpillJudge.MAIN, type, packageName, "Main", at = currentTime)))
    }

    @Test
    fun aPageBetweenTheFirstAndTheLastStaysSilentToo() =
        runTest {
            val muted = mutedAfterTheSpillOf(LINK, MAIL, TOP)

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true), muted)
        }

    @Test
    fun aPageThatCameUpAfterTheWindowIsSilentWithItsTaskToo() =
        runTest {
            val muted = mutedAfterTheSpillOf(LINK, MAIL, TOP, lastAfterMs = SurfaceConfig().spillWindowMs)

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true), muted)
        }

    /** The control: without a page between, the two muted at the move are all there are. */
    @Test
    fun aTaskWithTwoPagesStaysSilent() =
        runTest {
            val muted = mutedAfterTheSpillOf(LINK, MAIL)

            assertEquals(mapOf(MAIL to true, LINK to true), muted)
        }

    @Test
    fun aPageOfThisAppInItDoesNotMuteThisApp() =
        runTest {
            val muted = mutedAfterTheSpillOf(LINK, OWN, TOP)

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true), muted)
        }

    @Test
    fun aPageOfTheHomeAppInItDoesNotMuteTheHomeApp() =
        runTest {
            val muted = mutedAfterTheSpillOf(LINK, HOME_PACKAGE)

            assertEquals(mapOf(MAIL to true, LINK to true), muted)
        }

    /** Task [SPILLED], back on the agent display, has [packages] at its top and base there. */
    private fun onTheAgentDisplay(vararg packages: String) {
        helper.packagesOf[SPILLED] = packages.toList()
    }

    @Test
    fun anAppWhosePageTheTaskClosedAgainIsNotMuted() =
        runTest {
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true), muted)
        }

    @Test
    fun theSystemsPageThatWasConfirmedAndClosedDoesNotMuteTheSystem() =
        runTest {
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "com.android.systemui/Confirm", "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true), muted)
        }

    /** The helper tells the top and the base of a task only: the page between them is still there. */
    @Test
    fun anAppNotMutedBeforeWhosePageIsStillBetweenTwoOthersIsMuted() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Mid", "$TOP/Main")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true, GONE to true), muted)
        }

    /** Its window, looked at once the watch ends, is from before it was muted anew. */
    @Test
    fun anAppMutedBeforeStaysSilentThoughItsPageWasClosedAgain() =
        runTest {
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$MAIL/Compose", "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true), muted)
            assertEquals("muted anew", 2, helper.calls.count { it == "setAudioMuted $MAIL true" })
        }

    @Test
    fun aPageWhoseNameIsNotKnownLeavesAllOfItsTaskMuted() =
        runTest {
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", LINK, "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true, GONE to true), muted)
        }

    @Test
    fun aPageWhoseAppIsNotKnownLeavesAllOfItsTaskMuted() =
        runTest {
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "/Share", "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true, GONE to true), muted)
        }

    @Test
    fun aDisplayWhoseTasksCannotBeToldLeavesAllOfTheTaskMuted() =
        runTest {
            helper.unknownTop += TASKS_DISPLAY

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "$LINK/Main")

            assertEquals("the display asked about", setOf(TASKS_DISPLAY), helper.displays.keys)
            assertEquals(mapOf(MAIL to true, LINK to true, GONE to true), muted)
        }

    /** It came up once more after the last look at the main display. */
    @Test
    fun anAppBackOnTopOfItsTaskAfterItsPageWasClosedIsMuted() =
        runTest {
            onTheAgentDisplay(GONE, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true, GONE to true), muted)
        }

    /** [LINK] opened a page of its own over [GONE]'s: the task is not back at the one before. */
    @Test
    fun anotherPageOfTheSameAppDoesNotShowThatTheOneBeforeWasClosed() =
        runTest {
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "$LINK/Detail")

            assertEquals(mapOf(MAIL to true, LINK to true, GONE to true), muted)
        }

    @Test
    fun aPageOfAnotherAppWithTheSameNameDoesNotShowThatTheOneBeforeWasClosed() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "$TOP/Main")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true, GONE to true), muted)
        }

    /** [TOP]'s page, closed, was opened anew over [GONE]'s: the task is not back at it. */
    @Test
    fun aPageOpenedAnewAfterItWasClosedDoesNotShowThatTheOneBeforeWasClosed() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$TOP/Share", "$LINK/Main", "$GONE/Mid", "$TOP/Share")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true, GONE to true), muted)
        }

    @Test
    fun anAppWithOnePageClosedAndAnotherStillInTheTaskIsMuted() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/A", "$GONE/B", "$GONE/A", "$TOP/Main")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true, GONE to true), muted)
        }

    /** The task went back to [TOP]'s page, with its first one still under it. */
    @Test
    fun anAppWhosePageWasClosedOverAnotherThanTheFirstIsNotMuted() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$TOP/Mid", "$GONE/Share", "$TOP/Mid")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true), muted)
        }

    /** Another task shows a page like the first one of [SPILLED], which is not back at its own. */
    @Test
    fun aPageOfAnotherTaskDoesNotShowThatAPageOfThisOneWasClosed() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Mid", "$OTHER_TASK|$LINK/Main", "$TOP/Main")

            assertEquals("moved back too", TASKS_DISPLAY, helper.on[OTHER_TASK])
            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true, GONE to true), muted)
        }

    /** The helper's answer names [TOP], on top of the task, but not [LINK], the task's base. */
    @Test
    fun anAnswerWithoutTheBaseOfTheTaskLeavesAllOfItMuted() =
        runTest {
            onTheAgentDisplay(TOP)

            val muted = mutedAfterTheSpillOf("$TOP/First", "$GONE/Share", "$TOP/First")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true, GONE to true), muted)
        }

    @Test
    fun aTaskWhoseBaseIsNotKnownIsLeftMutedWhole() =
        runTest {
            base = null
            onTheAgentDisplay(LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Share", "$LINK/Main")

            assertEquals(mapOf(MAIL to true, LINK to true, GONE to true), muted)
        }

    /**
     * A known limitation, not what is wanted: here [LINK] opened its page a second time on top of
     * [GONE]'s, which is still under it. The arrivals are those of a task back at its first page,
     * so [GONE] is taken for closed and not muted.
     */
    @Test
    fun knownLimitationAPageOpenedASecondTimeOverAnotherAppsLeavesThatAppUnmuted() =
        runTest {
            onTheAgentDisplay(TOP, LINK)

            val muted = mutedAfterTheSpillOf("$LINK/Main", "$GONE/Mid", "$LINK/Main", "$TOP/Main")

            assertEquals(mapOf(MAIL to true, TOP to true, LINK to true), muted)
        }

    private companion object {
        /** The Android task that spills. */
        const val SPILLED = 7

        /** Another one that spills with it. */
        const val OTHER_TASK = 8
        const val LINK = "com.link"
        const val MAIL = "com.mail"
        const val TOP = "com.top"
        const val GONE = "com.gone"

        /** The id [FakeHelperCore] gives the task's display, the second one made: the probe's came first. */
        const val TASKS_DISPLAY = 12
    }
}
