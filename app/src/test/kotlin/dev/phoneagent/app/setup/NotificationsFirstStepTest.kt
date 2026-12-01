package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.NotPairedReason
import org.junit.Test

/**
 * Step 3 where the pairing notification cannot show (decisions 11-21 02:2x, 02:4x): the code is
 * typed in it, as leaving the settings closes the dialog, so once the user went to pair the step
 * asks to turn it on first, and the panel is the way left.
 */
class NotificationsFirstStepTest {
    private val notPaired = NO_HELPER.copy(notPaired = NotPairedReason.NEVER_PAIRED)

    /** The user went to pair while it could not show: nothing searched for. */
    private val went = PairingState(PairingStage.IDLE, null, withoutNotifications = true)

    /** The panel while the step asks: no notice, no hint of the notification, the way left. */
    private val first = PairingView(false, notice = null, noticeActions = emptyList(), withoutNotifications = true)

    private val pair =
        StepView(SetupStep.PAIRING, StepStatus.TODO, SetupIssue.NOT_PAIRED, listOf(SetupAction.START_PAIRING))

    private fun turnOn(
        issue: SetupIssue,
        action: SetupAction,
    ) = StepView(SetupStep.PAIRING, StepStatus.TODO, issue, listOf(action))

    private val notificationsOff = turnOn(SetupIssue.PAIRING_NOTIFICATIONS_OFF, SetupAction.OPEN_NOTIFICATION_SETTINGS)

    /** Step 3, the current step and the panel, for [facts]. */
    private fun shown(facts: SetupFacts): Triple<StepView, SetupStep?, PairingView?> {
        val view = STEPS.evaluate(facts)
        return Triple(view.steps.single { it.step == SetupStep.PAIRING }, view.current?.step, view.pairing)
    }

    @Test
    fun `gone to pair where the notification cannot show, step 3 asks to turn on what keeps it off`() {
        val facts = notPaired.copy(pairing = went)
        assertRows(
            listOf(
                // Without the permission (Android 13 on) the system has notifications off too.
                Triple(
                    "notifications off",
                    shown(facts.copy(notificationsOn = false)),
                    Triple(notificationsOff, SetupStep.PAIRING, first),
                ),
                Triple(
                    "the channel off",
                    shown(facts.copy(pairingChannelOff = true)),
                    Triple(
                        turnOn(SetupIssue.PAIRING_CHANNEL_OFF, SetupAction.OPEN_CHANNEL_SETTINGS),
                        SetupStep.PAIRING,
                        first,
                    ),
                ),
                Triple(
                    "both, notifications first",
                    shown(facts.copy(notificationsOn = false, pairingChannelOff = true)),
                    Triple(notificationsOff, SetupStep.PAIRING, first),
                ),
                // It can show, if maybe not pop up: as usual.
                Triple(
                    "the channel quiet",
                    shown(facts.copy(pairingChannelQuiet = true)),
                    Triple(pair, SetupStep.PAIRING, PairingView(false)),
                ),
                Triple("on", shown(facts), Triple(pair, SetupStep.PAIRING, PairingView(false))),
            ),
        )
    }

    @Test
    fun `the last try's problem goes to the panel while the step asks, and a try under way shows as one`() {
        val off = notPaired.copy(notificationsOn = false)
        val wrong =
            StepView(
                SetupStep.PAIRING,
                StepStatus.TODO,
                SetupIssue.PAIRING_WRONG_CODE,
                listOf(SetupAction.START_PAIRING),
            )
        assertRows(
            listOf(
                Triple(
                    "a problem kept",
                    shown(off.copy(pairing = went.copy(problem = PairingProblem.WRONG_CODE))),
                    Triple(
                        notificationsOff,
                        SetupStep.PAIRING,
                        first.copy(notice = SetupIssue.PAIRING_WRONG_CODE),
                    ),
                ),
                Triple(
                    "searching for a code typed here",
                    shown(off.copy(pairing = went.copy(stage = PairingStage.SEARCHING))),
                    Triple(notificationsOff, SetupStep.PAIRING, first),
                ),
                Triple(
                    "a code pairing",
                    shown(off.copy(pairing = went.copy(stage = PairingStage.PAIRING))),
                    Triple(StepView(SetupStep.PAIRING, StepStatus.WORKING), SetupStep.PAIRING, first.copy(busy = true)),
                ),
                // Before the user goes to pair, the step is as usual: "pair" is what asks.
                Triple("not gone to pair", shown(off), Triple(pair, SetupStep.PAIRING, PairingView(false))),
                Triple(
                    "not gone to pair, a problem kept",
                    shown(off.copy(pairing = PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE))),
                    Triple(
                        wrong,
                        SetupStep.PAIRING,
                        PairingView(false, SetupIssue.PAIRING_NOTIFICATIONS_OFF),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `paired, pairing again where it cannot show makes step 3 the one to do, until it can`() {
        assertRows(
            listOf(
                Triple(
                    "a helper running",
                    shown(SET_UP.copy(pairing = went, notificationsOn = false)),
                    Triple(notificationsOff, SetupStep.PAIRING, first),
                ),
                Triple(
                    "no helper",
                    shown(NO_HELPER.copy(pairing = went, notificationsOn = false)),
                    Triple(notificationsOff, SetupStep.PAIRING, first),
                ),
                Triple(
                    "back, and it can show",
                    shown(SET_UP.copy(pairing = went)),
                    Triple(StepView(SetupStep.PAIRING, StepStatus.DONE), null, null),
                ),
            ),
        )
    }
}
