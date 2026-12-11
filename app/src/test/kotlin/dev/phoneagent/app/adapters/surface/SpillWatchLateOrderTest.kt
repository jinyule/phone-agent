package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.LATE_SPILL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.MAIL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.SnapshotOptions
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The late check of the last watch after the next one opened: what comes up on
 * the main display as the next action starts is in one of the two watches, and each arrival is
 * judged by the watch whose window it is in.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchLateOrderTest {
    private val rig = SpillRig()

    private val launch: suspend SpillWatch.() -> ActionOutcome = { launch(LaunchTarget.App(MAIL, cold = false)) }

    /**
     * The first action, nothing coming up; then [second] 3 s into the first watch. Its watch's helper
     * call runs [atWatch]; reading the first watch's arrivals takes 2 ms.
     */
    private suspend fun SpillWatch.secondAction(
        second: suspend SpillWatch.() -> ActionOutcome = { act(rig.tap, null, judged = null) },
        afterFirst: () -> Unit = {},
        atWatch: () -> Unit = {},
    ): ActionOutcome {
        act(rig.tap, null, judged = null)
        afterFirst()
        rig.system.now = SINCE + 3_000
        var watches = 0
        rig.helper.onCall = { call ->
            if (call == "mainArrivals $SINCE") rig.system.now = SINCE + 3_002
            if (call.startsWith("watchMainScreen") && ++watches == 1) atWatch()
        }
        return second()
    }

    /** The spill is moved back by the late check, and the second action is not done. */
    private fun assertLateSpill(outcome: ActionOutcome) {
        assertEquals(ActionOutcome.Status.Failed(LATE_SPILL), outcome.status)
        assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        assertEquals(listOf("act", "snapshot FULL r1"), rig.inner.calls)
    }

    // A task-stack signal's scan records the spill as the second action starts; with the late
    // check first it would fall between that check's read and the second watch's start.

    @Test
    fun aSpillRecordedAsTheNextActionStartsIsMovedBackAndTheActionNotDone() =
        runTest(timeout = 30.seconds) {
            val outcome = rig.watch(this).secondAction { rig.up(rig.spill.copy(at = SINCE + 3_001)) }

            assertLateSpill(outcome)
        }

    @Test
    fun aSpillRecordedAsTheNextLaunchStartsIsMovedBackAndTheLaunchNotDone() =
        runTest(timeout = 30.seconds) {
            val outcome = rig.watch(this).secondAction(launch) { rig.up(rig.spill.copy(at = SINCE + 3_001)) }

            assertLateSpill(outcome)
        }

    // The second watch's own scan records the spill; with the late check first it would be the top
    // task before the second action, never a spill.

    @Test
    fun aSpillTheNextWatchRecordsAsItOpensIsMovedBackAndTheActionNotDone() =
        runTest(timeout = 30.seconds) {
            val outcome = rig.watch(this).secondAction { rig.up(rig.spill.copy(at = SINCE + 3_002)) }

            assertLateSpill(outcome)
        }

    @Test
    fun aSpillTheNextWatchRecordsAsItOpensForALaunchIsMovedBackAndTheLaunchNotDone() =
        runTest(timeout = 30.seconds) {
            val outcome = rig.watch(this).secondAction(launch) { rig.up(rig.spill.copy(at = SINCE + 3_002)) }

            assertLateSpill(outcome)
        }

    @Test
    fun aSpillBeforeTheNextActionIsMovedBackAndTheActionNotDone() =
        runTest(timeout = 30.seconds) {
            // The spill comes up between the two actions.
            val outcome = rig.watch(this).secondAction(afterFirst = { rig.up(rig.spill.copy(at = SINCE + 2_000)) })

            assertLateSpill(outcome)
        }

    @Test
    fun aSpillDuringTheNextActionIsMovedBackAfterIt() =
        runTest(timeout = 30.seconds) {
            // The spill comes up during the second action.
            val outcome =
                rig.watch(this).secondAction {
                    rig.inner.during = { rig.up(rig.spill.copy(at = SINCE + 3_003)) }
                }

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    /** Each move is answered and shows on the agent display, but the helper reads the task where it was. */
    private fun movesAnsweredWhereTheTaskWas() {
        rig.helper.move = { task, display ->
            rig.helper.top[display] = task
            true
        }
    }

    @Test
    fun aSpillMovedBackAfterAnActionIsNotMovedAgainByTheNextLateCheck() =
        runTest(timeout = 30.seconds) {
            movesAnsweredWhereTheTaskWas()
            rig.inner.during = { rig.up(rig.spill) }
            val watch = rig.watch(this)
            watch.act(rig.tap, null, judged = null)
            rig.inner.during = {}
            rig.system.now = SINCE + 3_000

            val outcome = watch.act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    @Test
    fun aSpillMovedBackLateIsNotMovedAgainByTheNextAction() =
        runTest(timeout = 30.seconds) {
            movesAnsweredWhereTheTaskWas()
            val watch = rig.watch(this)
            watch.secondAction(afterFirst = { rig.up(rig.spill.copy(at = SINCE + 2_000)) })
            rig.helper.onCall = {}
            rig.system.now = SINCE + 4_000

            val outcome = watch.act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    @Test
    fun theUsersAppShowingAgainAfterALateSpillIsLeftThere() =
        runTest(timeout = 30.seconds) {
            // The user's app 3 was on top before the first action; the spill the second watch saw on top
            // is moved back, and app 3 shows again. The watch not kept for the action not done is not the
            // one that judges it.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val watch = rig.watch(this)
            watch.secondAction { rig.up(rig.spill.copy(at = SINCE + 3_001)) }
            rig.helper.onCall = {}
            rig.up(rig.spill.copy(taskId = 3, packageName = USERS, from = SpillJudge.MAIN, at = SINCE + 3_010))
            rig.system.now = SINCE + 4_000

            watch.snapshot(SnapshotOptions())

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    @Test
    fun theTapsAreRecordedToTheEndOfTheWatchOpenedForAnActionALateSpillStopped() =
        runTest(timeout = 30.seconds) {
            val watch = rig.watch(this)
            watch.secondAction(afterFirst = { rig.up(rig.spill.copy(at = SINCE + 2_000)) })

            rig.userTap(SINCE + 3_000 + 6_000, USERS)

            assertEquals(listOf(SpillJudge.Tap(SINCE + 9_000, USERS)), rig.host.userTaps.recent())
        }

    @Test
    fun aSpillTheLateCheckReadsAfterItsWindowIsMovedBackAfterTheNextAction() =
        runTest(timeout = 30.seconds) {
            // Taken 1 ms before the first window ends, the late check reads 2 ms later: the spill there is in
            // the second watch's window only, and that watch judges it.
            val watch = rig.watch(this)
            watch.act(rig.tap, null, judged = null)
            rig.system.now = SINCE + 5_999
            var read = false
            rig.helper.onCall = { call ->
                if (call == "mainArrivals $SINCE" && !read) {
                    read = true
                    rig.system.now = SINCE + 6_002
                    rig.up(rig.spill.copy(at = SINCE + 6_001))
                }
            }

            val outcome = watch.act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    private companion object {
        const val USERS = "com.users"
    }
}
