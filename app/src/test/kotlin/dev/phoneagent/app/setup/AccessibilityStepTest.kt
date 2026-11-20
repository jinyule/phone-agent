package dev.phoneagent.app.setup

import org.junit.Test

/**
 * The accessibility step once the user agreed and the app may write the settings: a service that
 * is not listed was turned off by the user, unless a write of this process failed (decisions
 * 11-20 02:4x).
 */
class AccessibilityStepTest {
    /** Agreed, the permission held, ours not listed. */
    private val off = SET_UP.copy(permissionGranted = true, accessibilityListed = false, accessibilityConnected = false)

    private fun at(facts: SetupFacts) = facts.step(SetupStep.ACCESSIBILITY)

    private val notSaved =
        StepView(
            SetupStep.ACCESSIBILITY,
            StepStatus.TODO,
            SetupIssue.ACCESSIBILITY_NOT_SAVED,
            listOf(SetupAction.REPROBE, SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
        )

    @Test
    fun `not listed with no write of this process that failed, the user turned it off, and only they turn it on`() {
        val byUser =
            StepView(
                SetupStep.ACCESSIBILITY,
                StepStatus.TODO,
                SetupIssue.ACCESSIBILITY_OFF_BY_USER,
                listOf(SetupAction.REOPEN_ACCESSIBILITY),
            )
        assertRows(
            // A new process has no record; one that turned it on, bound or not, saw it written.
            listOf(null, SwitchStage.CONNECTED, SwitchStage.NOT_BOUND).map { stage ->
                Triple("$stage", at(off.copy(accessibilitySwitch = stage)), byUser)
            },
        )
    }

    @Test
    fun `a write of this process that failed was not saved, and probing again writes it once more`() {
        assertRows(
            listOf(
                Triple("not kept", at(off.copy(accessibilitySwitch = SwitchStage.NOT_KEPT)), notSaved),
                Triple("refused", at(off.copy(accessibilitySwitch = SwitchStage.REFUSED)), notSaved),
                Triple(
                    "refused, asked again in vain",
                    at(off.copy(accessibilitySwitch = SwitchStage.REFUSED, grant = GrantStage.FAILED)),
                    notSaved,
                ),
                Triple(
                    "refused, granted again, refused again",
                    at(off.copy(accessibilitySwitch = SwitchStage.REFUSED, grant = GrantStage.GRANTED)),
                    notSaved,
                ),
            ),
        )
    }

    @Test
    fun `while the helper is asked for the permission again after a refused write, the step is under way`() {
        val working = StepView(SetupStep.ACCESSIBILITY, StepStatus.WORKING)
        val asking = off.copy(accessibilitySwitch = SwitchStage.REFUSED, grant = GrantStage.GRANTING)
        assertRows(
            listOf(
                Triple("held", at(asking), working),
                Triple("taken back", at(asking.copy(permissionGranted = false)), working),
                // Only a refused write is asked again for: a grant under way after one not kept is not.
                Triple(
                    "not kept, a grant under way",
                    at(asking.copy(accessibilitySwitch = SwitchStage.NOT_KEPT)),
                    notSaved,
                ),
            ),
        )
    }

    @Test
    fun `a repair is under way, also while ours is out of the list, and one that got stuck says so`() {
        val listed = off.copy(accessibilityListed = true)
        val open = listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS)

        fun repair(
            facts: SetupFacts,
            stage: RepairStage?,
        ) = at(facts.copy(accessibilityRepair = stage))
        assertRows(
            listOf(
                Triple(
                    "repairing, listed",
                    repair(listed, RepairStage.REPAIRING),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.WORKING),
                ),
                Triple(
                    "repairing, out for a moment",
                    repair(off, RepairStage.REPAIRING),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.WORKING),
                ),
                Triple(
                    "stuck",
                    repair(listed, RepairStage.STUCK),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.TODO, SetupIssue.ACCESSIBILITY_STUCK, open),
                ),
                Triple(
                    "repaired, not bound again",
                    repair(listed, RepairStage.REPAIRED),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.TODO, SetupIssue.ACCESSIBILITY_NOT_BOUND, open),
                ),
                Triple(
                    "repairs spent",
                    repair(listed, RepairStage.KEEPS_STOPPING),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.TODO, SetupIssue.ACCESSIBILITY_KEEPS_STOPPING, open),
                ),
                Triple("repairs spent, then bound", repair(SET_UP, RepairStage.KEEPS_STOPPING).status, StepStatus.DONE),
                Triple("left out", repair(off, RepairStage.LEFT_OUT).issue, SetupIssue.ACCESSIBILITY_OFF_BY_USER),
                Triple("stuck, then bound", repair(SET_UP, RepairStage.STUCK).status, StepStatus.DONE),
            ),
        )
    }

    @Test
    fun `without the agreement or the permission, or below Android 14, it is turned on by hand as before`() {
        val open = SetupAction.OPEN_ACCESSIBILITY_SETTINGS
        val info = SetupAction.OPEN_APP_INFO
        val failed = SwitchStage.NOT_KEPT

        fun actions(facts: SetupFacts) = at(facts).issue to at(facts).actions
        assertRows(
            listOf(
                Triple(
                    "not agreed",
                    actions(off.copy(autoSetupAgreed = false)),
                    SetupIssue.ACCESSIBILITY_OFF_RESTRICTED to listOf(SetupAction.START_AUTO_SETUP, open, info),
                ),
                Triple(
                    "not held",
                    actions(off.copy(permissionGranted = false, accessibilitySwitch = failed)),
                    SetupIssue.ACCESSIBILITY_OFF_RESTRICTED to listOf(open, info),
                ),
                Triple(
                    "on 13",
                    actions(off.copy(sdk = RESTRICTED_SETTINGS_SDK, accessibilitySwitch = failed)),
                    SetupIssue.ACCESSIBILITY_OFF_RESTRICTED to listOf(open, info),
                ),
                Triple(
                    "listed, not bound",
                    actions(off.copy(accessibilityListed = true, accessibilitySwitch = failed)),
                    SetupIssue.ACCESSIBILITY_NOT_BOUND to listOf(open),
                ),
                Triple("on", actions(SET_UP.copy(permissionGranted = true)), null to emptyList()),
            ),
        )
    }
}
