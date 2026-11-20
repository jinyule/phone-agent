@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.SnapshotOptions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * This app starting another app for the user ([dev.phoneagent.app.adapters.screen.UserTaps.ownLaunch],
 * WP14 C r3 item 4): its first arrival within the time given, by when it came up, and the next
 * pages of its task while it stays on top are the user's, whether or not a watch was open as it
 * started; another app, or another task of the same app, still spills. The first arrival read uses
 * the start up, also one that is no spill or after the window (C r4 K1); the task back on top after
 * another app is judged again. The cells of wp04 (p3, p3b, C r3 N1) and Codex (C r3 S1). The
 * accepted gap of phase1 §3.8, a first arrival this app never reads, is pinned as it is.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchOwnLaunchTest {
    private val rig = SpillRig()
    private val config = SurfaceConfig(ownLaunchValidMs = VALID_MS)

    /** Settings in a new task of its own. */
    private val settings = rig.spill.copy(taskId = 8, packageName = SETTINGS, basePackage = SETTINGS)

    private fun TestScope.watch() = rig.watch(this, config)

    /**
     * An action, then this app starts Settings at [link] and the next action starts at [next];
     * Settings comes up 400 ms after the link.
     */
    private suspend fun SpillWatch.linkThenNextActionAt(
        link: Long,
        next: Long,
    ): ActionOutcome {
        act(rig.tap, null)
        rig.system.now = link
        rig.host.userTaps.ownLaunch(link, SETTINGS)
        rig.system.now = next
        rig.inner.during = { rig.up(settings.copy(at = link + 400)) }
        return act(rig.tap, null)
    }

    @Test
    fun anAppThisAppStartedJustBeforeTheNextActionIsLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // wp04's p3: the start is before the next watch's since.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3

            val outcome = watch().linkThenNextActionAt(link = SINCE + 3_000, next = SINCE + 3_100)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), rig.moves)
            assertEquals(emptyList<String>(), rig.held.mutes())
        }

    @Test
    fun anAppThisAppStartedJustAfterTheNextActionStartedIsLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // p3's control.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3

            watch().linkThenNextActionAt(link = SINCE + 3_150, next = SINCE + 3_100)

            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun anAppThisAppStartedAfterTheLastWindowIsLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // Codex's cell: the first window ends at 16000, Settings is started at 17000, the next
            // watch opens at 17100 and Settings comes up at 17400.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3

            watch().linkThenNextActionAt(link = SINCE + 7_000, next = SINCE + 7_100)

            assertEquals(emptyList<String>(), rig.moves)
            assertEquals(emptyList<String>(), rig.held.mutes())
        }

    @Test
    fun aSpillOfAnotherAppAfterAnAppThisAppStartedIsStillMovedBack() =
        runTest(timeout = 30.seconds) {
            // wp04's p3b: the user's link on this app's page starts Settings; the action makes CHAT spill.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 200))
                rig.up(rig.spill)
            }

            val outcome = watch().act(rig.tap, null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    @Test
    fun anotherTaskOfTheAppThisAppStartedIsMovedBack() =
        runTest(timeout = 30.seconds) {
            // Codex's ProposedLeaseRuleProbe: the app and the time alone would let a second,
            // independent arrival of Settings within the time go too.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 400))
                rig.up(settings.copy(taskId = 9, at = SINCE + 1_000))
            }

            watch().act(rig.tap, null)

            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    @Test
    fun aStartWhoseFirstArrivalIsAPageInThisAppsOwnTaskVouchesForNoOtherTaskOfItsApp() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 N1, finding K1 (C r5 L4): this app opens a page of Settings without a new
            // task (an app's details page), so it lands in this app's own task, on top of this app's
            // page; then another task of Settings comes up. anotherTaskOfTheAppThisAppStartedIsMovedBack
            // is its control, the first arrival in a task of its own (wp04's control K1).
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = OWN_TASK
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 400).inThisAppsOwnTask())
                rig.up(settings.copy(taskId = 9, at = SINCE + 1_000))
            }

            watch().act(rig.tap, null)

            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    @Test
    fun aPageInThisAppsOwnTaskWithNoStartUsesNothingUpAndIsNoSpillNorInUse() =
        runTest(timeout = 30.seconds) {
            // The cell above with no start (C r5 L4): the page in this app's task is neither moved
            // nor the user's app in use, and it leaves the other task of Settings a spill.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = OWN_TASK
            rig.inner.during = {
                rig.up(settings.copy(at = SINCE + 400).inThisAppsOwnTask())
                rig.up(settings.copy(taskId = 9, at = SINCE + 1_000))
            }

            val outcome = watch().act(rig.tap, null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    /** This arrival as a page turned in this app's own task, [OWN_TASK], on top of the main display. */
    private fun MainArrival.inThisAppsOwnTask() =
        copy(taskId = OWN_TASK, basePackage = rig.system.ownPackage, from = SpillJudge.MAIN, sameTask = true)

    @Test
    fun theNextPagesOfTheTaskThisAppStartedAreTheUsersToo() =
        runTest(timeout = 30.seconds) {
            // Settings goes on from the page it was started at to another one, by itself.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 400))
                rig.up(settings.copy(at = SINCE + 450, from = SpillJudge.MAIN, sameTask = true))
            }

            watch().act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun aNextPageOfTheTaskThisAppStartedUsesUpAnotherStartOfItsAppItFits() =
        runTest(timeout = 30.seconds) {
            // Codex's C r4 S1 (C r5 L2): two starts of Settings; the first one's task turns a page
            // within the second one's time, the second start's first arrival (a start of an app
            // with a task lands in it); then another task of Settings comes up, a spill.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 200))
                rig.host.userTaps.ownLaunch(SINCE + 220, SETTINGS)
                rig.up(settings.copy(at = SINCE + 250, from = SpillJudge.MAIN, sameTask = true))
                rig.up(settings.copy(taskId = 9, at = SINCE + 300))
            }

            watch().act(rig.tap, null)

            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    @Test
    fun anAppThisAppStartedIsLeftWithTheUserWhenItsArrivalIsReadLate() =
        runTest(timeout = 30.seconds) {
            // Settings came up within the time of the start; the action ends long after that.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 100 + VALID_MS))
                rig.system.now = SINCE + 100 + VALID_MS + 3_000
            }

            watch().act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun anAppThatComesUpAfterTheTimeOfTheStartIsMovedBack() =
        runTest(timeout = 30.seconds) {
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 100 + VALID_MS + 1))
            }

            watch().act(rig.tap, null)

            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun aStartIsMatchedWithTheFirstArrivalOfItsAppAlsoWhenATouchMadeItTheUsers() =
        runTest(timeout = 30.seconds) {
            // wp04's C r3 N3 O2: the user's touch on this app's link is kept (a touch start has no
            // package), so Settings' first arrival is the user's by the touch too. The start is
            // asked for first all the same, and used up by it: another task of Settings in the next
            // action, 1200 ms after the start, is moved back.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            rig.inner.during = {
                val touch = AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
                rig.host.userTaps.offer(A11yEvent(SpillJudge.MAIN, touch, null, null, at = SINCE + 50))
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 400))
            }
            watch.act(rig.tap, null)
            rig.system.now = SINCE + 1_000
            rig.inner.during = { rig.up(settings.copy(taskId = 9, at = SINCE + 1_300)) }

            watch.act(rig.tap, null)

            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    @Test
    fun aStartWhoseFirstArrivalIsGoneByTheReadVouchesForNoOtherTaskOfItsApp() =
        runTest(timeout = 30.seconds) {
            // wp04's C r3 N1 (a); anotherTaskOfTheAppThisAppStartedIsMovedBack is its control.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 400))
                // The user closes the Settings task this app started before the action ends.
                rig.helper.on[8] = -1
                rig.up(settings.copy(taskId = 9, at = SINCE + 1_000))
            }

            watch().act(rig.tap, null)

            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    @Test
    fun aStartWhoseFirstArrivalCameUpAfterTheWindowVouchesForNoArrivalOfTheNextWatch() =
        runTest(timeout = 30.seconds) {
            // Codex's C r3 S1 across two watches: the window ends at SINCE + 6000; Settings, started
            // at SINCE + 5950, comes up at SINCE + 6050, read as the action ends; the next watch opens
            // at SINCE + 6200 and another task of Settings comes up in it.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 5_950, SETTINGS)
                rig.up(settings.copy(at = SINCE + 6_050))
                rig.system.now = SINCE + 6_100
            }
            watch.act(rig.tap, null)
            rig.system.now = SINCE + 6_200
            rig.inner.during = { rig.up(settings.copy(taskId = 9, at = SINCE + 6_400)) }

            watch.act(rig.tap, null)

            assertEquals(listOf("moveTask 9 $AGENT"), rig.moves)
        }

    @Test
    fun theTaskThisAppStartedOnTopAgainAfterAnotherAppIsJudgedAgain() =
        runTest(timeout = 30.seconds) {
            // Codex's C r3 S1 within one task: its next page is the user's (as in
            // theNextPagesOfTheTaskThisAppStartedAreTheUsersToo); once another app came up on top of
            // it, its task coming up again with no sign of the user's hand is a spill.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 200))
                rig.up(settings.copy(at = SINCE + 210, from = SpillJudge.MAIN, sameTask = true))
                rig.system.now = SINCE + 250
            }
            watch.act(rig.tap, null)
            val first = rig.moves.toList()
            rig.up(rig.spill.copy(taskId = 7, at = SINCE + 400))
            rig.up(settings.copy(at = SINCE + 450, from = SpillJudge.MAIN))
            rig.system.now = SINCE + 500

            watch.snapshot(SnapshotOptions())

            assertEquals("the start and its next page", emptyList<String>(), first)
            assertEquals(listOf("moveTask 7 $AGENT", "moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun theNextPageOfTheTaskOnTopAgainAfterAnotherAppIsNotTheUsersEither() =
        runTest(timeout = 30.seconds) {
            // Once judged again, the task is no longer one this app started: a page it turns next,
            // the task staying on top, does not make the spill the user's.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            rig.inner.during = {
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings.copy(at = SINCE + 200))
                rig.system.now = SINCE + 250
            }
            watch.act(rig.tap, null)
            rig.up(rig.spill.copy(taskId = 7, at = SINCE + 400))
            rig.up(settings.copy(at = SINCE + 450, from = SpillJudge.MAIN))
            rig.up(settings.copy(at = SINCE + 460, from = SpillJudge.MAIN, sameTask = true))
            rig.system.now = SINCE + 500

            watch.snapshot(SnapshotOptions())

            assertEquals(listOf("moveTask 7 $AGENT", "moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun anAcceptedGapAStartWhoseAppCameUpBetweenTwoWatchesVouchesForTheNextArrivalOfItsApp() =
        runTest(timeout = 30.seconds) {
            // wp04's C r3 N1 (b), pinned as it is (fix list C r4 K1, phase1 §3.8): this app starts
            // Settings at SINCE + 7000, after the first window; it is on top at SINCE + 7300 with no
            // watch open, so the helper records no arrival of it, and the app cannot see one. The
            // next action makes another task of Settings come up, 800 ms after the start: the start
            // vouches for it. Closing this needs the helper to record outside a window too.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            watch.act(rig.tap, null)
            rig.system.now = SINCE + 7_000
            rig.host.userTaps.ownLaunch(SINCE + 7_000, SETTINGS)
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 8
            rig.system.now = SINCE + 7_500
            rig.inner.during = { rig.up(settings.copy(taskId = 9, at = SINCE + 7_800)) }

            watch.act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun anAcceptedGapAStartMadeInAWatchWhoseAppCameUpAfterItVouchesForTheNextArrivalOfItsApp() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 N2 (i), record K1, pinned as it is (C r5 L5): the gap goes by the arrival,
            // not the start. This app starts Settings at SINCE + 5900, the first window still open;
            // Settings comes up after the window and after the app's last read, so the helper records
            // no arrival of it. The next watch opens at SINCE + 6200 and another task of Settings
            // comes up at SINCE + 6400: the start vouches for it.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            watch.act(rig.tap, null)
            rig.system.now = SINCE + 5_900
            rig.host.userTaps.ownLaunch(SINCE + 5_900, SETTINGS)
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 8
            rig.system.now = SINCE + 6_200
            rig.inner.during = { rig.up(settings.copy(taskId = 9, at = SINCE + 6_400)) }

            watch.act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun anAcceptedGapAFirstArrivalRecordedButNeverReadLeavesTheStartToTheNextArrivalOfItsApp() =
        runTest(timeout = 30.seconds) {
            // wp04's C r4 N2 (ii), its finding K1 pinned as it is (C r5 L5): the action's own read is
            // at its end. This app starts Settings at SINCE + 5000; it comes up at SINCE + 5300 and
            // the helper records it within the window (the fake records whatever is up), but no act
            // or snapshot follows within the window, so this app never reads it. The next watch opens
            // at SINCE + 6100, past the first window, and reads from there on; another task of
            // Settings comes up at SINCE + 6300, 1300 ms after the start: the start vouches for it.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = watch()
            watch.act(rig.tap, null)
            rig.system.now = SINCE + 5_000
            rig.host.userTaps.ownLaunch(SINCE + 5_000, SETTINGS)
            rig.up(settings.copy(at = SINCE + 5_300))
            rig.system.now = SINCE + 6_100
            rig.inner.during = { rig.up(settings.copy(taskId = 9, at = SINCE + 6_300)) }

            watch.act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
        }

    private companion object {
        const val SETTINGS = "com.android.settings"
        const val VALID_MS = 2_000L

        /** This app's own task, on top of the main display. */
        const val OWN_TASK = 3
    }
}
