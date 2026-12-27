package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import org.junit.Assert.assertEquals
import org.junit.Test

/** The helper, permission and accessibility steps. */
class HelperStepTest {
    private fun helper(facts: SetupFacts): StepView = facts.step(SetupStep.HELPER)

    @Test
    fun `before the first launch the helper step is working, and says a refusal from before may be retried`() {
        assertEquals(StepView(SetupStep.HELPER, StepStatus.WORKING), helper(NO_HELPER))
        assertEquals(
            StepView(SetupStep.HELPER, StepStatus.WORKING, SetupIssue.UNAUTHORIZED_RETRYING),
            helper(NO_HELPER.copy(refusals = 1)),
        )
    }

    @Test
    fun `a launch in this process speaks for itself over the refusal from before`() {
        val facts = NO_HELPER.copy(refusals = 1, launch = report(LaunchKind.NO_HANDOFF))
        assertEquals(SetupIssue.NO_HANDOFF, helper(facts).issue)
    }

    @Test
    fun `each launch kind tells the user its own thing`() {
        val retry = listOf(SetupAction.RETRY_LAUNCH)
        val copy = listOf(SetupAction.COPY_DIAGNOSTICS)
        val expected =
            mapOf(
                LaunchKind.LAUNCHED to StepView(SetupStep.HELPER, StepStatus.WORKING),
                LaunchKind.ALREADY_CONNECTED to StepView(SetupStep.HELPER, StepStatus.WORKING),
                LaunchKind.NEVER_PAIRED to StepView(SetupStep.HELPER, StepStatus.WORKING),
                LaunchKind.IDENTITY_REPLACED to StepView(SetupStep.HELPER, StepStatus.WORKING),
                LaunchKind.USER_UNPAIRED to StepView(SetupStep.HELPER, StepStatus.WORKING),
                // The pairing step says to pair again.
                LaunchKind.IDENTITY_UNUSABLE to StepView(SetupStep.HELPER, StepStatus.TODO),
                LaunchKind.WIRELESS_DEBUGGING_OFF to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.HELPER_STOPPED, retry),
                LaunchKind.UNAUTHORIZED to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.UNAUTHORIZED_RETRY, retry),
                LaunchKind.NO_CONNECTION to
                    StepView(
                        SetupStep.HELPER,
                        StepStatus.TODO,
                        SetupIssue.NO_CONNECTION,
                        listOf(SetupAction.OPEN_DEVELOPER_OPTIONS, SetupAction.RETRY_LAUNCH),
                    ),
                LaunchKind.CONNECTION_ERROR to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.CONNECTION_ERROR, retry),
                LaunchKind.NO_NONCE to StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.NO_NONCE, copy),
                LaunchKind.COMMAND_TOO_LONG to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.COMMAND_TOO_LONG, copy),
                LaunchKind.COMMAND_REFUSED to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.COMMAND_REFUSED, retry),
                LaunchKind.COMMAND_UNFINISHED to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.COMMAND_UNFINISHED, retry),
                LaunchKind.COMMAND_EXIT_STATUS to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.COMMAND_EXIT_STATUS, retry),
                LaunchKind.NO_HANDOFF to StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.NO_HANDOFF, retry),
                LaunchKind.TOO_MANY_EARLY_EXITS to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.TOO_MANY_EARLY_EXITS, retry),
                LaunchKind.IDENTITY_UNREADABLE to
                    StepView(
                        SetupStep.HELPER,
                        StepStatus.TODO,
                        SetupIssue.IDENTITY_UNREADABLE,
                        listOf(SetupAction.RETRY_LAUNCH, SetupAction.RE_PAIR),
                    ),
                LaunchKind.UNEXPECTED_FAILURE to
                    StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.UNEXPECTED_FAILURE, retry),
            )
        assertEquals(LaunchKind.entries.toSet(), expected.keys)
        assertRows(
            expected.map { (kind, view) ->
                Triple("$kind", helper(NO_HELPER.copy(launch = report(kind))), view)
            },
        )
    }

    @Test
    fun `wireless debugging off is said only while it is not on again`() {
        val off = report(LaunchKind.WIRELESS_DEBUGGING_OFF)
        assertRows(
            listOf(
                Triple("on again", helper(NO_HELPER.copy(launch = off)).issue, SetupIssue.HELPER_STOPPED),
                Triple(
                    "still off",
                    helper(NO_HELPER.copy(launch = off, wirelessDebugging = false)).issue,
                    SetupIssue.WIRELESS_DEBUGGING_OFF,
                ),
                Triple(
                    "unreadable",
                    helper(NO_HELPER.copy(launch = off, wirelessDebugging = null)).issue,
                    SetupIssue.WIRELESS_DEBUGGING_OFF,
                ),
            ),
        )
    }

    @Test
    fun `a refusal asks to pair again only after the configured run of them on record`() {
        fun issue(
            refusals: Int,
            config: SetupConfig = SetupConfig(),
            repeats: Int = 1,
        ) = SetupSteps(config)
            .evaluate(NO_HELPER.copy(refusals = refusals, launch = report(LaunchKind.UNAUTHORIZED, repeats)))
            .steps
            .single { it.step == SetupStep.HELPER }
            .issue
        val three = SetupConfig(unauthorizedRepeats = 3)
        assertRows(
            listOf(
                Triple("1 of 2", issue(1), SetupIssue.UNAUTHORIZED_RETRY),
                Triple("2 of 2", issue(2), SetupIssue.UNAUTHORIZED_PERSISTENT),
                Triple("3 of 2", issue(3), SetupIssue.UNAUTHORIZED_PERSISTENT),
                Triple("2 of 3", issue(2, three), SetupIssue.UNAUTHORIZED_RETRY),
                Triple("3 of 3", issue(3, three), SetupIssue.UNAUTHORIZED_PERSISTENT),
                // The run in this process is only for the diagnostics.
                Triple("1 of 2, 5 in this process", issue(1, repeats = 5), SetupIssue.UNAUTHORIZED_RETRY),
                Triple("2 of 2, 1 in this process", issue(2, repeats = 1), SetupIssue.UNAUTHORIZED_PERSISTENT),
            ),
        )
    }

    @Test
    fun `a first refusal offers to retry, one that persists only to pair again`() {
        val refused = NO_HELPER.copy(launch = report(LaunchKind.UNAUTHORIZED))
        val todo = StepStatus.TODO
        assertEquals(
            StepView(SetupStep.HELPER, todo, SetupIssue.UNAUTHORIZED_RETRY, listOf(SetupAction.RETRY_LAUNCH)),
            helper(refused.copy(refusals = 1)),
        )
        assertEquals(
            StepView(SetupStep.HELPER, todo, SetupIssue.UNAUTHORIZED_PERSISTENT, listOf(SetupAction.RE_PAIR)),
            helper(refused.copy(refusals = 2)),
        )
    }

    @Test
    fun `the permission is needed only for accessibility, and only a running helper can grant it`() {
        val off = SET_UP.copy(accessibilityListed = false, autoSetupAgreed = false)
        assertRows(
            listOf(
                Triple(
                    "granted",
                    SET_UP
                        .copy(
                            permissionGranted = true,
                            accessibilityListed = false,
                        ).step(SetupStep.PERMISSION)
                        .status,
                    StepStatus.DONE,
                ),
                Triple("accessibility on", SET_UP.step(SetupStep.PERMISSION).status, StepStatus.NOT_NEEDED),
                Triple(
                    "no helper",
                    off.copy(helperConnected = false).step(SetupStep.PERMISSION),
                    StepView(SetupStep.PERMISSION, StepStatus.TODO),
                ),
                Triple(
                    "helper, not agreed",
                    off.step(SetupStep.PERMISSION),
                    StepView(
                        SetupStep.PERMISSION,
                        StepStatus.TODO,
                        SetupIssue.PERMISSION_MISSING,
                        listOf(SetupAction.START_AUTO_SETUP, SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `once the user agreed, the permission step is where the grant asked of the helper stands`() {
        val agreed = SET_UP.copy(accessibilityListed = false)
        val todo = StepView(SetupStep.PERMISSION, StepStatus.TODO)
        val rows =
            listOf(
                Triple("not asked", null, todo),
                Triple("asked", GrantStage.GRANTING, StepView(SetupStep.PERMISSION, StepStatus.WORKING)),
                Triple(
                    "failed",
                    GrantStage.FAILED,
                    StepView(
                        SetupStep.PERMISSION,
                        StepStatus.TODO,
                        SetupIssue.PERMISSION_GRANT_FAILED,
                        listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS, SetupAction.COPY_DIAGNOSTICS),
                    ),
                ),
                Triple(
                    "not allowed",
                    GrantStage.NOT_ALLOWED,
                    StepView(
                        SetupStep.PERMISSION,
                        StepStatus.TODO,
                        SetupIssue.PERMISSION_GRANT_REFUSED,
                        listOf(SetupAction.COPY_DIAGNOSTICS),
                    ),
                ),
                // The helper's step says it went away.
                Triple("not answered", GrantStage.NO_ANSWER, todo),
                // Taken back since (pm revoke): nothing the setup can tell the user.
                Triple("granted, not held", GrantStage.GRANTED, todo),
            ).map { (label, stage, want) -> Triple(label, agreed.copy(grant = stage).step(SetupStep.PERMISSION), want) }
        val held = agreed.copy(permissionGranted = true, grant = GrantStage.FAILED)
        val on = SET_UP.copy(grant = GrantStage.FAILED)
        val gone = agreed.copy(helperConnected = false, grant = GrantStage.FAILED)
        assertRows(
            rows +
                listOf(
                    Triple("held", held.step(SetupStep.PERMISSION), StepView(SetupStep.PERMISSION, StepStatus.DONE)),
                    Triple(
                        "accessibility on",
                        on.step(SetupStep.PERMISSION),
                        StepView(SetupStep.PERMISSION, StepStatus.NOT_NEEDED),
                    ),
                    Triple("no helper", gone.step(SetupStep.PERMISSION), todo),
                ),
        )
    }

    @Test
    fun `while the app turns accessibility on the step is under way, until the service is bound`() {
        val switching = SET_UP.copy(accessibilitySwitch = SwitchStage.SWITCHING)
        val working = StepView(SetupStep.ACCESSIBILITY, StepStatus.WORKING)
        assertRows(
            listOf(
                Triple(
                    "bound",
                    switching.step(SetupStep.ACCESSIBILITY),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.DONE),
                ),
                Triple("listed", switching.copy(accessibilityConnected = false).step(SetupStep.ACCESSIBILITY), working),
                Triple(
                    "not listed yet",
                    switching.copy(accessibilityListed = false).step(SetupStep.ACCESSIBILITY),
                    working,
                ),
            ),
        )
    }

    @Test
    fun `accessibility is done only when listed and bound, and says which is missing`() {
        val open = listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS)
        val restricted = listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS, SetupAction.OPEN_APP_INFO)

        fun at(facts: SetupFacts) = facts.step(SetupStep.ACCESSIBILITY)
        assertRows(
            listOf(
                Triple("on", at(SET_UP), StepView(SetupStep.ACCESSIBILITY, StepStatus.DONE)),
                Triple(
                    "not bound",
                    at(SET_UP.copy(accessibilityConnected = false)),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.TODO, SetupIssue.ACCESSIBILITY_NOT_BOUND, open),
                ),
                Triple(
                    "bound, no longer listed",
                    at(SET_UP.copy(accessibilityListed = false)),
                    StepView(
                        SetupStep.ACCESSIBILITY,
                        StepStatus.TODO,
                        SetupIssue.ACCESSIBILITY_OFF_RESTRICTED,
                        restricted,
                    ),
                ),
                Triple(
                    "off on 13",
                    at(
                        SET_UP.copy(
                            sdk = RESTRICTED_SETTINGS_SDK,
                            accessibilityListed = false,
                            accessibilityConnected = false,
                        ),
                    ),
                    StepView(
                        SetupStep.ACCESSIBILITY,
                        StepStatus.TODO,
                        SetupIssue.ACCESSIBILITY_OFF_RESTRICTED,
                        restricted,
                    ),
                ),
                Triple(
                    "off on 12L",
                    at(
                        SET_UP.copy(
                            sdk = RESTRICTED_SETTINGS_SDK - 1,
                            accessibilityListed = false,
                            accessibilityConnected = false,
                        ),
                    ),
                    StepView(SetupStep.ACCESSIBILITY, StepStatus.TODO, SetupIssue.ACCESSIBILITY_OFF, open),
                ),
            ),
        )
    }

    @Test
    fun `every issue has its actions`() {
        val retry = listOf(SetupAction.RETRY_LAUNCH)
        val copy = listOf(SetupAction.COPY_DIAGNOSTICS)
        val pair = listOf(SetupAction.START_PAIRING)
        val open = listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS)
        val expected =
            mapOf(
                SetupIssue.NO_WIFI to listOf(SetupAction.OPEN_WIFI_SETTINGS),
                SetupIssue.DEVELOPER_OPTIONS_OFF to listOf(SetupAction.OPEN_DEVICE_INFO),
                SetupIssue.DEVELOPER_OPTIONS_UNREADABLE to emptyList(),
                SetupIssue.WIRELESS_DEBUGGING_OFF to listOf(SetupAction.OPEN_DEVELOPER_OPTIONS),
                SetupIssue.WIRELESS_DEBUGGING_UNREADABLE to listOf(SetupAction.OPEN_DEVELOPER_OPTIONS),
                SetupIssue.NOT_PAIRED to pair,
                SetupIssue.IDENTITY_REPLACED to pair,
                SetupIssue.PAIRING_NO_SERVICE to pair,
                SetupIssue.PAIRING_UNREACHABLE to pair,
                SetupIssue.PAIRING_REJECTED to pair,
                SetupIssue.PAIRING_WRONG_CODE to pair,
                SetupIssue.PAIRING_TIMEOUT to pair,
                SetupIssue.PAIRING_ERROR to pair,
                SetupIssue.PAIRING_KEY_STORE_FAILED to pair,
                SetupIssue.PAIRING_CODE_INVALID to emptyList(),
                SetupIssue.PAIRING_NOTIFICATIONS_OFF to listOf(SetupAction.OPEN_NOTIFICATION_SETTINGS),
                SetupIssue.PAIRING_CHANNEL_OFF to listOf(SetupAction.OPEN_CHANNEL_SETTINGS),
                SetupIssue.PAIRING_CHANNEL_QUIET to listOf(SetupAction.OPEN_CHANNEL_SETTINGS),
                SetupIssue.UNAUTHORIZED_RETRY to retry,
                SetupIssue.UNAUTHORIZED_PERSISTENT to listOf(SetupAction.RE_PAIR),
                SetupIssue.LAUNCHES_STOPPED to listOf(SetupAction.START_AUTO_SETUP),
                SetupIssue.HELPER_STOPPED to retry,
                SetupIssue.NO_CONNECTION to listOf(SetupAction.OPEN_DEVELOPER_OPTIONS, SetupAction.RETRY_LAUNCH),
                SetupIssue.CONNECTION_ERROR to retry,
                SetupIssue.NO_NONCE to copy,
                SetupIssue.COMMAND_TOO_LONG to copy,
                SetupIssue.COMMAND_REFUSED to retry,
                SetupIssue.COMMAND_UNFINISHED to retry,
                SetupIssue.COMMAND_EXIT_STATUS to retry,
                SetupIssue.NO_HANDOFF to retry,
                SetupIssue.TOO_MANY_EARLY_EXITS to retry,
                SetupIssue.IDENTITY_UNREADABLE to listOf(SetupAction.RETRY_LAUNCH, SetupAction.RE_PAIR),
                SetupIssue.UNEXPECTED_FAILURE to retry,
                SetupIssue.PERMISSION_MISSING to
                    listOf(SetupAction.START_AUTO_SETUP, SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                SetupIssue.PERMISSION_GRANT_FAILED to open + copy,
                SetupIssue.PERMISSION_GRANT_REFUSED to copy,
                SetupIssue.ACCESSIBILITY_OFF to listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                SetupIssue.ACCESSIBILITY_OFF_RESTRICTED to open + SetupAction.OPEN_APP_INFO,
                SetupIssue.ACCESSIBILITY_NOT_BOUND to listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                SetupIssue.ACCESSIBILITY_STUCK to listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                SetupIssue.ACCESSIBILITY_KEEPS_STOPPING to listOf(SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                SetupIssue.ACCESSIBILITY_NOT_SAVED to
                    listOf(SetupAction.REPROBE, SetupAction.OPEN_ACCESSIBILITY_SETTINGS),
                SetupIssue.ACCESSIBILITY_OFF_BY_USER to listOf(SetupAction.REOPEN_ACCESSIBILITY),
                SetupIssue.BACKGROUND_SCREEN_CHECK_LATE to copy,
            ) + UNPAIRED.associateWith { pair + SetupAction.OPEN_DEVELOPER_OPTIONS } +
                NOTHING_TO_DO.associateWith { emptyList() }
        assertEquals(SetupIssue.entries.toSet(), expected.keys)
        assertRows(expected.map { (issue, want) -> Triple("$issue", actions(issue), want) })
    }
}

/** Unpaired, all of it or not: pair again, or the system's own list of paired devices. */
private val UNPAIRED = listOf(SetupIssue.USER_UNPAIRED, SetupIssue.USER_UNPAIRED_KEY_LEFT, SetupIssue.UNPAIR_FAILED)

/**
 * What the app settles by itself, or not at all, and what is said right where the user acts on it:
 * no action of its own.
 */
private val NOTHING_TO_DO =
    listOf(
        SetupIssue.UNAUTHORIZED_RETRYING,
        SetupIssue.STOP_NOT_SAVED,
        SetupIssue.BACKGROUND_SCREEN_NOT_READY,
        SetupIssue.BACKGROUND_SCREEN_IN_USE,
        SetupIssue.BACKGROUND_SCREEN_PROBE_FAILED,
        SetupIssue.BACKGROUND_SCREEN_CREATE_FAILED,
    )
