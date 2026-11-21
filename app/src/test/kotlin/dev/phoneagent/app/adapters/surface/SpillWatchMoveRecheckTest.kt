package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.CHAT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.core.ports.ActionOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The user's taps and this app's starts for the user, read again just before each move back
 * (WP14 C r3 item 3, Codex's C r2 S3): a spill the user took after the verdicts is left with them,
 * neither moved nor muted, and reported as opened for the user; one this app started for them is
 * left and reported so too (C r4 K5, Codex's C r3 S5). A spill left for a tap is not matched with
 * a start: the start is left to the next spill of its app (C r7 C7-2).
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchMoveRecheckTest {
    private val rig = SpillRig()

    /** A second spill, of [OTHER], after [SpillRig.spill]. */
    private val second = rig.spill.copy(taskId = 8, packageName = OTHER, basePackage = OTHER, at = SINCE + 300)

    /** Two spills come up during the action; the user taps the second one while the first one moves. */
    private fun userTakesTheSecondWhileTheFirstMoves() {
        rig.inner.during = {
            rig.up(rig.spill.copy(at = SINCE + 200))
            rig.up(second)
        }
        rig.helper.onCall = { call ->
            if (call == "moveTask 7 $AGENT") {
                rig.system.now = SINCE + 400
                rig.userTap(SINCE + 400, OTHER)
            }
        }
    }

    @Test
    fun aSpillTheUserTakesWhileAnotherOneMovesIsLeftWithItsSound() =
        runTest(timeout = 30.seconds) {
            // Codex's userTakingTheSecondSpillWhileTheFirstMovesMustPreventItsMute.
            userTakesTheSecondWhileTheFirstMoves()

            rig.watch(this).act(rig.tap, null)

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
            assertEquals(null, rig.helper.muted[OTHER])
            assertEquals(listOf(CHAT), rig.held.mutes())
        }

    @Test
    fun aSpillTheUserTakesBeforeItsMoveIsReportedAsOpenedForTheUser() =
        runTest(timeout = 30.seconds) {
            userTakesTheSecondWhileTheFirstMoves()

            val outcome = rig.watch(this).act(rig.tap, null)

            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
        }

    @Test
    fun aTapAfterTheVerdictsAndBeforeTheFirstMoveKeepsThatSpillWithTheUser() =
        runTest(timeout = 30.seconds) {
            rig.inner.during = { rig.up(rig.spill) }
            // The move back starts by listening to the display's events: the tap comes then.
            rig.host.onEvents = { rig.userTap(SINCE + 400, CHAT) }

            val outcome = rig.watch(this).act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
        }

    @Test
    fun aTapOfAnotherAppBeforeTheMoveDoesNotKeepTheSpill() =
        runTest(timeout = 30.seconds) {
            rig.inner.during = { rig.up(rig.spill) }
            rig.host.onEvents = { rig.userTap(SINCE + 400, OTHER) }

            val outcome = rig.watch(this).act(rig.tap, null)

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
        }

    @Test
    fun aTapOfTheSpillFromBeforeItCameUpDoesNotKeepIt() =
        runTest(timeout = 30.seconds) {
            // Only a tap at or after its arrival, as for the verdicts: one before it is no sign the
            // user took this arrival.
            rig.inner.during = { rig.up(rig.spill) }
            rig.host.onEvents = { rig.userTap(rig.spill.at - 1, CHAT) }

            rig.watch(this).act(rig.tap, null)

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
        }

    @Test
    fun anAppThisAppStartedForTheUserSeenOnlyBeforeItsMoveIsLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // This app's start is recorded after the verdicts (its time read before them).
            rig.inner.during = { rig.up(rig.spill) }
            rig.host.onEvents = { rig.host.userTaps.ownLaunch(SINCE + 100, CHAT) }

            val outcome = rig.watch(this).act(rig.tap, null)

            assertEquals(emptyList<String>(), rig.moves)
            assertEquals(emptyList<String>(), rig.held.mutes())
            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
        }

    @Test
    fun anAppThisAppStartedForTheUserSeenWhileAnotherOneMovesIsReportedAsOpenedForTheUser() =
        runTest(timeout = 30.seconds) {
            // The other spill is moved back; the one this app started is left and still wins.
            rig.inner.during = {
                rig.up(rig.spill.copy(at = SINCE + 200))
                rig.up(second)
            }
            rig.helper.onCall = { call ->
                if (call == "moveTask 7 $AGENT") rig.host.userTaps.ownLaunch(SINCE + 100, OTHER)
            }

            val outcome = rig.watch(this).act(rig.tap, null)

            assertEquals(listOf("moveTask 7 $AGENT"), rig.moves)
            assertEquals(listOf(CHAT), rig.held.mutes())
            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
        }

    @Test
    fun aSpillTheUserTookBeforeItsMoveLeavesAStartSeenThenToTheNextSpillOfItsApp() =
        runTest(timeout = 30.seconds) {
            // Codex's C r6 anArrivalAlreadyKeptByALateTapDoesNotUseTheLateStartDuringReread (C r7
            // C7-2): tasks 7 and 8 of CHAT. As task 7 is read again before its move, the user's tap
            // in CHAT after task 7 came up and this app's start of CHAT before both are seen. Task 7
            // is left for the tap and not matched with the start; task 8, read again, is: both stay
            // on the main display, neither muted.
            rig.inner.during = {
                rig.up(rig.spill)
                rig.up(rig.spill.copy(taskId = 8, at = SINCE + 400))
            }
            var reads = 0
            val watch =
                rig.watch(this) {
                    reads++
                    // The connection's fourth read: task 7's read again before its move.
                    if (reads == 4) {
                        rig.userTap(SINCE + 350, CHAT)
                        rig.host.userTaps.ownLaunch(SINCE + 100, CHAT)
                    }
                    rig.host
                }

            val outcome = watch.act(rig.tap, null)

            assertEquals(ActionOutcome.Effect.OPENED_FOR_USER, outcome.effect)
            assertEquals("both tasks left", emptyList<String>(), rig.moves)
            assertEquals(emptyMap<String, Boolean>(), rig.helper.muted)
        }

    private companion object {
        const val OTHER = "com.other"
    }
}
