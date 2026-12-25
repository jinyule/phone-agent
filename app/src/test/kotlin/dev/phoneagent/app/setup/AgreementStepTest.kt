package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.NotPairedReason
import org.junit.Test

/** Where the setup asks the user to agree to the automatic steps, and offers to start them (design §2.5). */
class AgreementStepTest {
    /** Not agreed, the helper running, neither the permission nor accessibility there yet. */
    private val notAgreed =
        SET_UP.copy(autoSetupAgreed = false, accessibilityListed = false, accessibilityConnected = false)

    private fun asks(facts: SetupFacts) = STEPS.evaluate(facts).askAgreement

    @Test
    fun `below Android 14 the page does not ask`() {
        assertRows(listOf(30, 32, 33).map { sdk -> Triple("$sdk", asks(notAgreed.copy(sdk = sdk)), false) })
    }

    @Test
    fun `the page has the automatic steps from Android 14 on, agreed or not, and none below`() {
        assertRows(
            listOf(
                Triple("16, not agreed", STEPS.evaluate(notAgreed).automatic, true),
                Triple("16, agreed and set up", STEPS.evaluate(SET_UP).automatic, true),
                Triple("on 14", STEPS.evaluate(notAgreed.copy(sdk = BACKGROUND_SCREEN_SDK)).automatic, true),
                Triple("13", STEPS.evaluate(notAgreed.copy(sdk = BACKGROUND_SCREEN_SDK - 1)).automatic, false),
                Triple("11", STEPS.evaluate(notAgreed.copy(sdk = 30)).automatic, false),
            ),
        )
    }

    @Test
    fun `from Android 14 it asks before the user agreed, while the permission is to do`() {
        assertRows(
            listOf(
                Triple("helper running", asks(notAgreed), true),
                Triple("no helper yet", asks(notAgreed.copy(helperConnected = false)), true),
                Triple("on 14", asks(notAgreed.copy(sdk = BACKGROUND_SCREEN_SDK)), true),
            ),
        )
    }

    @Test
    fun `once the user agreed it does not ask`() {
        val agreed = notAgreed.copy(autoSetupAgreed = true)
        assertRows(
            listOf(
                Triple("helper running", asks(agreed), false),
                Triple("no helper yet", asks(agreed.copy(helperConnected = false)), false),
                Triple("permission held", asks(agreed.copy(permissionGranted = true)), false),
            ),
        )
    }

    @Test
    fun `it asks while only accessibility is to do, and not once nothing is`() {
        // Granted some other way (adb): the permission step is done, accessibility still to do. The
        // permission step is not needed only once accessibility is done, so that pair cannot be.
        val held = notAgreed.copy(permissionGranted = true)
        val statuses = listOf(held.step(SetupStep.PERMISSION).status, held.step(SetupStep.ACCESSIBILITY).status)
        assertRows(
            listOf(
                Triple("steps", statuses, listOf(StepStatus.DONE, StepStatus.TODO)),
                Triple("only accessibility", asks(held), true),
                Triple("listed, not bound", asks(held.copy(accessibilityListed = true)), true),
                Triple("nothing to do", asks(SET_UP.copy(autoSetupAgreed = false)), false),
            ),
        )
    }

    @Test
    fun `once the user stopped the automatic steps it asks, also with nothing else to do, until they agree again`() {
        val stopped = SET_UP.copy(autoSetupAgreed = false, launchesStopped = true)
        assertRows(
            listOf(
                Triple("helper running, accessibility on", asks(stopped), true),
                Triple("no helper", asks(stopped.copy(helperConnected = false)), true),
                Triple("agreed, launches not resumed yet", asks(stopped.copy(autoSetupAgreed = true)), false),
                Triple("on 13", asks(stopped.copy(sdk = BACKGROUND_SCREEN_SDK - 1)), false),
            ),
        )
    }

    @Test
    fun `with the launches stopped the helper step offers to start, never to retry, and a helper that runs is done`() {
        val stopped = NO_HELPER.copy(autoSetupAgreed = false, launchesStopped = true)
        val start =
            StepView(
                SetupStep.HELPER,
                StepStatus.TODO,
                SetupIssue.LAUNCHES_STOPPED,
                listOf(SetupAction.START_AUTO_SETUP),
            )
        val unpaired = stopped.copy(notPaired = NotPairedReason.USER_UNPAIRED)
        assertRows(
            listOf(
                Triple("no launch in this process", stopped.step(SetupStep.HELPER), start),
                Triple(
                    "refused before",
                    stopped.copy(refusals = 1).step(SetupStep.HELPER),
                    start,
                ),
                Triple(
                    "a launch that failed",
                    stopped.copy(launch = report(LaunchKind.NO_HANDOFF)).step(SetupStep.HELPER),
                    start,
                ),
                Triple(
                    "a helper runs",
                    stopped.copy(helperConnected = true).step(SetupStep.HELPER),
                    StepView(SetupStep.HELPER, StepStatus.DONE),
                ),
                Triple("not paired", unpaired.step(SetupStep.HELPER), StepView(SetupStep.HELPER, StepStatus.TODO)),
            ),
        )
    }

    @Test
    fun `before the user agreed the permission and accessibility offer to start, from Android 14 only`() {
        val start = SetupAction.START_AUTO_SETUP
        val open = SetupAction.OPEN_ACCESSIBILITY_SETTINGS
        val info = SetupAction.OPEN_APP_INFO

        fun actions(facts: SetupFacts) = facts.step(SetupStep.ACCESSIBILITY).actions
        assertRows(
            listOf(
                Triple(
                    "permission",
                    notAgreed.step(SetupStep.PERMISSION),
                    StepView(SetupStep.PERMISSION, StepStatus.TODO, SetupIssue.PERMISSION_MISSING, listOf(start, open)),
                ),
                Triple(
                    "accessibility",
                    notAgreed.step(SetupStep.ACCESSIBILITY),
                    StepView(
                        SetupStep.ACCESSIBILITY,
                        StepStatus.TODO,
                        SetupIssue.ACCESSIBILITY_OFF_RESTRICTED,
                        listOf(start, open, info),
                    ),
                ),
                Triple(
                    "accessibility, no helper",
                    actions(notAgreed.copy(helperConnected = false)),
                    listOf(start, open, info),
                ),
                Triple("accessibility, agreed", actions(notAgreed.copy(autoSetupAgreed = true)), listOf(open, info)),
                Triple(
                    "accessibility on 13",
                    actions(notAgreed.copy(sdk = RESTRICTED_SETTINGS_SDK)),
                    listOf(open, info),
                ),
                Triple(
                    "accessibility on 12L",
                    actions(notAgreed.copy(sdk = RESTRICTED_SETTINGS_SDK - 1)),
                    listOf(open),
                ),
                Triple("listed, not bound", actions(notAgreed.copy(accessibilityListed = true)), listOf(open)),
            ),
        )
    }
}
