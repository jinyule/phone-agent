package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.AGENT
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.MAIL
import dev.phoneagent.app.adapters.surface.SpillRig.Companion.SINCE
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * This app's own page on the main display opening another app for the user while an action runs:
 * neither a spill nor the user's app in use; this app's other clicks are still not
 * the user's hand.
 */
@RunWith(AndroidJUnit4::class)
class SpillWatchOwnAppTest {
    private val rig = SpillRig()

    private val own get() = rig.system.ownPackage

    /** Settings in a new task of its own, on top of the main display. */
    private val settings = rig.spill.copy(taskId = 8, packageName = SETTINGS, basePackage = SETTINGS)

    @Test
    fun aPageThisAppStartsInItsOwnTaskIsLeftThereAndNotReportedAsOpenedForTheUser() =
        runTest(timeout = 30.seconds) {
            // This app's page (task 3) is on top; its link starts Settings without a new task.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            val inOwnTask =
                rig.spill.copy(3, SETTINGS, basePackage = own, from = SpillJudge.MAIN, sameTask = true)
            rig.inner.during = {
                rig.userTap(SINCE + 100, own)
                rig.helper.arrivals += inOwnTask
            }

            val outcome = rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun anAppThisAppStartsForTheUserIsLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // This app's page is on top; its link starts Settings in a new task.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.userTap(SINCE + 100, own)
                rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.up(settings)
            }

            val outcome = rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), rig.moves)
            assertEquals(emptyList<String>(), rig.held.mutes())
        }

    @Test
    fun anAppTheUserOpensByTappingAnotherAppIsLeftWithTheUser() =
        runTest(timeout = 30.seconds) {
            // The control to the cell above: the user taps another app, not this app's link,
            // and Settings comes up.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.userTap(SINCE + 100, OTHER)
                rig.up(settings)
            }

            val outcome = rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.CHANGED, outcome.effect)
            assertEquals(emptyList<String>(), rig.moves)
        }

    @Test
    fun anAppThisAppFailedToStartForTheUserIsNoSignOfTheUsersHand() =
        runTest(timeout = 30.seconds) {
            // The start this app recorded failed; Settings then comes up from the action.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                val start = rig.host.userTaps.ownLaunch(SINCE + 100, SETTINGS)
                rig.host.userTaps.revoke(start)
                rig.up(settings)
            }

            val outcome = rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun aClickOnThisAppsOwnControlsIsNoSignOfTheUsersHand() =
        runTest(timeout = 30.seconds) {
            // The user presses this app's stop button as the action's app spills.
            rig.helper.top[FakeHelperCore.MAIN_DISPLAY] = 3
            rig.inner.during = {
                rig.userTap(SINCE + 100, own)
                rig.up(settings)
            }

            val outcome = rig.watch(this).act(rig.tap, null, judged = null)

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(listOf("moveTask 8 $AGENT"), rig.moves)
        }

    @Test
    fun theAgentsLaunchIsNoSignOfTheUsersHand() =
        runTest(timeout = 30.seconds) {
            rig.inner.during = { rig.up(settings) }

            val outcome = rig.watch(this).launch(LaunchTarget.App(MAIL, cold = false))

            assertEquals(ActionOutcome.Effect.SPILLED_BACK, outcome.effect)
            assertEquals(emptyList<SpillJudge.Tap>(), rig.host.userTaps.recent())
        }

    private companion object {
        const val OTHER = "com.other"
        const val SETTINGS = "com.android.settings"
    }
}
