package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.NotPairedReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Step 3 while paired and pairing again (decisions 11-20 08:5x): it holds the setup up only while
 * the pairing the user started runs; once that ends it is done again, whatever its last try left.
 */
class RePairingStepTest {
    private val idle = PairingState.IDLE
    private val searching = PairingState(PairingStage.SEARCHING, null)
    private val wrongCode = PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE)
    private val pairing = PairingState(PairingStage.PAIRING, null)

    /** A pairing again that failed and was left: the problem is still kept. */
    private val leftFailed = PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE)

    private val wrong =
        StepView(SetupStep.PAIRING, StepStatus.TODO, SetupIssue.PAIRING_WRONG_CODE, listOf(SetupAction.START_PAIRING))

    /** Step 3, the current step and the panel, for [facts]. */
    private fun shown(facts: SetupFacts): Triple<StepView, SetupStep?, PairingView?> {
        val view = STEPS.evaluate(facts)
        return Triple(view.steps.single { it.step == SetupStep.PAIRING }, view.current?.step, view.pairing)
    }

    @Test
    fun `while paired, step 3 holds the setup up only while a pairing runs, with this try's problem`() {
        val done = StepView(SetupStep.PAIRING, StepStatus.DONE)
        val searchingView = StepView(SetupStep.PAIRING, StepStatus.TODO)
        val working = StepView(SetupStep.PAIRING, StepStatus.WORKING)
        val panel = PairingView(busy = false)
        val busy = PairingView(busy = true)
        val rows =
            listOf(true, false).flatMap { helper ->
                val paired = SET_UP.copy(helperConnected = helper)
                // Done with a helper; without one, the helper step is the current one.
                val after = if (helper) null else SetupStep.HELPER
                listOf(
                    Triple("helper $helper, idle", shown(paired.copy(pairing = idle)), Triple(done, after, null)),
                    Triple(
                        "helper $helper, left failed",
                        shown(paired.copy(pairing = leftFailed)),
                        Triple(done, after, null),
                    ),
                    Triple(
                        "helper $helper, searching",
                        shown(paired.copy(pairing = searching)),
                        Triple(searchingView, SetupStep.PAIRING, panel),
                    ),
                    Triple(
                        "helper $helper, searching after a wrong code",
                        shown(paired.copy(pairing = wrongCode)),
                        Triple(wrong, SetupStep.PAIRING, panel),
                    ),
                    Triple(
                        "helper $helper, pairing",
                        shown(paired.copy(pairing = pairing)),
                        Triple(working, SetupStep.PAIRING, busy),
                    ),
                )
            }
        assertRows(rows)
    }

    @Test
    fun `a helper running on a pairing the record no longer holds is the same, and idle it needs none`() {
        val replaced = SET_UP.copy(notPaired = NotPairedReason.IDENTITY_REPLACED)
        assertRows(
            listOf(
                Triple(
                    "idle",
                    shown(replaced.copy(pairing = leftFailed)),
                    Triple(StepView(SetupStep.PAIRING, StepStatus.NOT_NEEDED), null, null),
                ),
                Triple(
                    "searching",
                    shown(replaced.copy(pairing = wrongCode)),
                    Triple(wrong, SetupStep.PAIRING, PairingView(busy = false)),
                ),
            ),
        )
    }

    @Test
    fun `while pairing again the step asks to turn the notification on, and the panel says it is quiet`() {
        val paired = SET_UP.copy(pairing = searching)
        val first = PairingView(busy = false, notice = null, noticeActions = emptyList(), withoutNotifications = true)
        val off =
            StepView(
                SetupStep.PAIRING,
                StepStatus.TODO,
                SetupIssue.PAIRING_NOTIFICATIONS_OFF,
                listOf(SetupAction.OPEN_NOTIFICATION_SETTINGS),
            )
        assertEquals(Triple(off, SetupStep.PAIRING, first), shown(paired.copy(notificationsOn = false)))
        assertEquals(SetupIssue.PAIRING_CHANNEL_QUIET, shown(paired.copy(pairingChannelQuiet = true)).third?.notice)
    }

    @Test
    fun `a pairing again that failed and was left is done on step 3, and a broken pairing still shows on step 4`() {
        val facts =
            NO_HELPER.copy(pairing = leftFailed, launch = report(LaunchKind.UNAUTHORIZED), refusals = 2)
        val view = STEPS.evaluate(facts)
        assertEquals(StepView(SetupStep.PAIRING, StepStatus.DONE), view.steps.single { it.step == SetupStep.PAIRING })
        assertEquals(
            StepView(
                SetupStep.HELPER,
                StepStatus.TODO,
                SetupIssue.UNAUTHORIZED_PERSISTENT,
                listOf(SetupAction.RE_PAIR),
            ),
            view.current,
        )
    }

    @Test
    fun `an identity a launch cannot use asks on step 3 to pair again, while step 4 waits without a hint`() {
        // Decisions 11-21 03:1x: the record still holds the pairing; only the launch says so.
        val unusable = NO_HELPER.copy(launch = report(LaunchKind.IDENTITY_UNUSABLE))
        val again =
            StepView(
                SetupStep.PAIRING,
                StepStatus.TODO,
                SetupIssue.IDENTITY_REPLACED,
                listOf(SetupAction.START_PAIRING),
            )
        val panel = PairingView(busy = false)
        assertRows(
            listOf(
                Triple("idle", shown(unusable), Triple(again, SetupStep.PAIRING, panel)),
                Triple("step 4", unusable.step(SetupStep.HELPER), StepView(SetupStep.HELPER, StepStatus.TODO)),
                Triple("left failed", shown(unusable.copy(pairing = leftFailed)).first, again),
                Triple(
                    "searching",
                    shown(unusable.copy(pairing = searching)),
                    Triple(StepView(SetupStep.PAIRING, StepStatus.TODO), SetupStep.PAIRING, panel),
                ),
                Triple(
                    "pairing",
                    shown(unusable.copy(pairing = pairing)).first,
                    StepView(SetupStep.PAIRING, StepStatus.WORKING),
                ),
                Triple(
                    "a helper connected since",
                    shown(unusable.copy(helperConnected = true)).first,
                    StepView(SetupStep.PAIRING, StepStatus.DONE),
                ),
                // A pairing that failed after setting it aside: the record holds none, and says why.
                Triple(
                    "not paired since",
                    shown(unusable.copy(notPaired = NotPairedReason.IDENTITY_REPLACED)).first,
                    again,
                ),
                Triple(
                    "not paired since, a wrong code left",
                    shown(unusable.copy(notPaired = NotPairedReason.IDENTITY_REPLACED, pairing = leftFailed)).first,
                    wrong,
                ),
            ),
        )
    }

    @Test
    fun `not paired, step 3 is as before`() {
        val notPaired = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)
        assertRows(
            listOf(
                Triple(
                    "idle",
                    shown(notPaired).first,
                    StepView(
                        SetupStep.PAIRING,
                        StepStatus.TODO,
                        SetupIssue.NOT_PAIRED,
                        listOf(SetupAction.START_PAIRING),
                    ),
                ),
                Triple(
                    "searching",
                    shown(notPaired.copy(pairing = searching)).first,
                    StepView(
                        SetupStep.PAIRING,
                        StepStatus.TODO,
                        SetupIssue.NOT_PAIRED,
                        listOf(SetupAction.START_PAIRING),
                    ),
                ),
                Triple("left failed", shown(notPaired.copy(pairing = leftFailed)).first, wrong),
                Triple(
                    "pairing",
                    shown(notPaired.copy(pairing = pairing)).first,
                    StepView(SetupStep.PAIRING, StepStatus.WORKING),
                ),
            ),
        )
    }
}
