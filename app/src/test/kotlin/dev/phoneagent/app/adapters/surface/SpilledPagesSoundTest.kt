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
 * are looked at too ([SpillWatch] and [MainDisplaySounds] over one [HelperSurfaces]).
 */
@RunWith(AndroidJUnit4::class)
class SpilledPagesSoundTest {
    private val host = FakeHost()
    private val helper = FakeHelperCore()
    private val task = TaskId("t1")

    /**
     * What is muted a while after an action during which task [SPILLED], started as [LINK], showed
     * [pages] on the main display, 100 ms apart, the last one [lastAfterMs] after the one before;
     * [MAIL] was muted for the agent before.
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
                    pages.forEachIndexed { index, packageName ->
                        delay(if (index == pages.lastIndex) lastAfterMs else 100)
                        shows(packageName, first = index == 0)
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

    /** [packageName]'s page comes up in task [SPILLED]: the helper's arrival and the window's event. */
    private fun TestScope.shows(
        packageName: String,
        first: Boolean,
    ) {
        helper.top[FakeHelperCore.MAIN_DISPLAY] = SPILLED
        helper.arrivals +=
            MainArrival(
                SPILLED,
                packageName,
                userId = 0,
                at = currentTime,
                from = if (first) SpillJudge.NEW else SpillJudge.MAIN,
                sameTask = !first,
                standard = true,
                now = SpillJudge.MAIN,
                seq = 0,
                basePackage = LINK,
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

    private companion object {
        /** The Android task that spills. */
        const val SPILLED = 7
        const val LINK = "com.link"
        const val MAIL = "com.mail"
        const val TOP = "com.top"
    }
}
