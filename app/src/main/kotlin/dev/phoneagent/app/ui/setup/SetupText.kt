package dev.phoneagent.app.ui.setup

import androidx.annotation.StringRes
import dev.phoneagent.app.R
import dev.phoneagent.app.setup.ModeReason
import dev.phoneagent.app.setup.SetupAction
import dev.phoneagent.app.setup.SetupIssue
import dev.phoneagent.app.setup.SetupMode
import dev.phoneagent.app.setup.SetupStep
import dev.phoneagent.app.setup.StepStatus

/** The setup screen's words (design §8.1): the shell-uid helper is the "enhanced service" here. */
@StringRes
internal fun stepTitle(step: SetupStep): Int =
    when (step) {
        SetupStep.WIFI -> R.string.setup_step_wifi
        SetupStep.DEVELOPER_OPTIONS -> R.string.setup_step_developer_options
        SetupStep.WIRELESS_DEBUGGING -> R.string.setup_step_wireless_debugging
        SetupStep.PAIRING -> R.string.setup_step_pairing
        SetupStep.HELPER -> R.string.setup_step_helper
        SetupStep.PERMISSION -> R.string.setup_step_permission
        SetupStep.ACCESSIBILITY -> R.string.setup_step_accessibility
        SetupStep.BACKGROUND_SCREEN -> R.string.setup_step_background_screen
    }

/** How [status] reads, or `null` for a step that is not shown. */
@StringRes
internal fun statusText(status: StepStatus): Int? =
    when (status) {
        StepStatus.DONE -> R.string.setup_status_done
        StepStatus.TODO -> R.string.setup_status_todo
        StepStatus.WORKING -> R.string.setup_status_working
        StepStatus.UNKNOWN -> R.string.setup_status_unknown
        StepStatus.NOT_NEEDED -> null
    }

@StringRes
internal fun issueText(issue: SetupIssue): Int = ISSUE_TEXT.getValue(issue)

@StringRes
@Suppress("CyclomaticComplexMethod") // One flat branch per action, kept exhaustive by the compiler.
internal fun actionText(action: SetupAction): Int =
    when (action) {
        SetupAction.START_PAIRING -> R.string.setup_action_start_pairing
        SetupAction.RE_PAIR -> R.string.setup_action_re_pair
        SetupAction.OPEN_WIFI_SETTINGS -> R.string.setup_action_wifi
        SetupAction.OPEN_DEVICE_INFO -> R.string.setup_action_device_info
        SetupAction.OPEN_DEVELOPER_OPTIONS -> R.string.setup_action_developer_options
        SetupAction.OPEN_NOTIFICATION_SETTINGS -> R.string.setup_action_notification_settings
        SetupAction.OPEN_CHANNEL_SETTINGS -> R.string.setup_action_channel_settings
        SetupAction.PAIR_IN_APP -> R.string.setup_action_pair_in_app
        SetupAction.OPEN_ACCESSIBILITY_SETTINGS -> R.string.setup_action_accessibility
        SetupAction.OPEN_APP_INFO -> R.string.setup_action_app_info
        SetupAction.RETRY_LAUNCH -> R.string.setup_action_retry
        SetupAction.COPY_DIAGNOSTICS -> R.string.setup_copy_diagnostics
        SetupAction.START_AUTO_SETUP -> R.string.setup_action_start_auto_setup
        SetupAction.REOPEN_ACCESSIBILITY -> R.string.setup_action_reopen_accessibility
        SetupAction.REPROBE -> R.string.setup_action_reprobe
        SetupAction.UNPAIR -> R.string.setup_action_unpair
        SetupAction.STOP_AUTO_SETUP -> R.string.setup_action_stop_auto_setup
    }

@StringRes
internal fun modeText(mode: SetupMode): Int =
    when (mode) {
        SetupMode.BACKGROUND_SCREEN -> R.string.setup_mode_background_screen
        SetupMode.MAIN_SCREEN -> R.string.setup_mode_main_screen
    }

/** Why tasks run on the main screen; a check that failed reads as it does before a task starts. */
@StringRes
internal fun modeReasonText(reason: ModeReason): Int =
    when (reason) {
        ModeReason.API_TOO_OLD -> R.string.setup_mode_reason_api_too_old
        ModeReason.PROBE_FAILED -> R.string.main_reason_probe_failed
        ModeReason.CREATE_FAILED -> R.string.main_reason_create_failed
    }

/** Every issue's text; a map, as a `when` over all of them is too long a method for detekt. */
private val ISSUE_TEXT: Map<SetupIssue, Int> =
    mapOf(
        SetupIssue.NO_WIFI to R.string.setup_issue_no_wifi,
        SetupIssue.DEVELOPER_OPTIONS_OFF to R.string.setup_issue_developer_options_off,
        SetupIssue.DEVELOPER_OPTIONS_UNREADABLE to R.string.setup_issue_developer_options_unreadable,
        SetupIssue.WIRELESS_DEBUGGING_OFF to R.string.setup_issue_wireless_debugging_off,
        SetupIssue.WIRELESS_DEBUGGING_UNREADABLE to R.string.setup_issue_wireless_debugging_unreadable,
        SetupIssue.NOT_PAIRED to R.string.setup_issue_not_paired,
        SetupIssue.IDENTITY_REPLACED to R.string.setup_issue_identity_replaced,
        SetupIssue.USER_UNPAIRED to R.string.setup_issue_user_unpaired,
        SetupIssue.USER_UNPAIRED_KEY_LEFT to R.string.setup_issue_user_unpaired_key_left,
        SetupIssue.UNPAIR_FAILED to R.string.setup_issue_unpair_failed,
        SetupIssue.PAIRING_NO_SERVICE to R.string.setup_issue_pairing_no_service,
        SetupIssue.PAIRING_UNREACHABLE to R.string.setup_issue_pairing_unreachable,
        SetupIssue.PAIRING_REJECTED to R.string.setup_issue_pairing_rejected,
        SetupIssue.PAIRING_WRONG_CODE to R.string.setup_issue_pairing_wrong_code,
        SetupIssue.PAIRING_TIMEOUT to R.string.setup_issue_pairing_timeout,
        SetupIssue.PAIRING_ERROR to R.string.setup_issue_pairing_error,
        SetupIssue.PAIRING_KEY_STORE_FAILED to R.string.setup_issue_pairing_key_store_failed,
        SetupIssue.PAIRING_CODE_INVALID to R.string.setup_issue_pairing_code_invalid,
        SetupIssue.PAIRING_NOTIFICATIONS_OFF to R.string.setup_issue_pairing_notifications_off,
        SetupIssue.PAIRING_CHANNEL_OFF to R.string.setup_issue_pairing_channel_off,
        SetupIssue.PAIRING_CHANNEL_QUIET to R.string.setup_issue_pairing_channel_quiet,
        SetupIssue.UNAUTHORIZED_RETRYING to R.string.setup_issue_unauthorized_retrying,
        SetupIssue.UNAUTHORIZED_RETRY to R.string.setup_issue_unauthorized_retry,
        SetupIssue.UNAUTHORIZED_PERSISTENT to R.string.setup_issue_unauthorized_persistent,
        SetupIssue.LAUNCHES_STOPPED to R.string.setup_issue_launches_stopped,
        SetupIssue.STOP_NOT_SAVED to R.string.setup_issue_stop_not_saved,
        SetupIssue.HELPER_STOPPED to R.string.setup_issue_helper_stopped,
        SetupIssue.NO_CONNECTION to R.string.setup_issue_no_connection,
        SetupIssue.CONNECTION_ERROR to R.string.setup_issue_connection_error,
        SetupIssue.NO_NONCE to R.string.setup_issue_no_nonce,
        SetupIssue.COMMAND_TOO_LONG to R.string.setup_issue_command_too_long,
        SetupIssue.COMMAND_REFUSED to R.string.setup_issue_command_refused,
        SetupIssue.COMMAND_UNFINISHED to R.string.setup_issue_command_unfinished,
        SetupIssue.COMMAND_EXIT_STATUS to R.string.setup_issue_command_exit_status,
        SetupIssue.NO_HANDOFF to R.string.setup_issue_no_handoff,
        SetupIssue.TOO_MANY_EARLY_EXITS to R.string.setup_issue_too_many_early_exits,
        SetupIssue.IDENTITY_UNREADABLE to R.string.setup_issue_identity_unreadable,
        SetupIssue.UNEXPECTED_FAILURE to R.string.setup_issue_unexpected_failure,
        SetupIssue.PERMISSION_MISSING to R.string.setup_issue_permission_missing,
        SetupIssue.PERMISSION_GRANT_FAILED to R.string.setup_issue_permission_grant_failed,
        SetupIssue.PERMISSION_GRANT_REFUSED to R.string.setup_issue_permission_grant_refused,
        SetupIssue.ACCESSIBILITY_OFF to R.string.setup_issue_accessibility_off,
        SetupIssue.ACCESSIBILITY_OFF_RESTRICTED to R.string.setup_issue_accessibility_off_restricted,
        SetupIssue.ACCESSIBILITY_NOT_BOUND to R.string.setup_issue_accessibility_not_bound,
        SetupIssue.ACCESSIBILITY_STUCK to R.string.setup_issue_accessibility_stuck,
        SetupIssue.ACCESSIBILITY_KEEPS_STOPPING to R.string.setup_issue_accessibility_keeps_stopping,
        SetupIssue.ACCESSIBILITY_NOT_SAVED to R.string.setup_issue_accessibility_not_saved,
        SetupIssue.ACCESSIBILITY_OFF_BY_USER to R.string.setup_issue_accessibility_off_by_user,
        SetupIssue.BACKGROUND_SCREEN_NOT_READY to R.string.setup_issue_background_screen_not_ready,
        SetupIssue.BACKGROUND_SCREEN_IN_USE to R.string.setup_issue_background_screen_in_use,
        SetupIssue.BACKGROUND_SCREEN_CHECK_LATE to R.string.setup_issue_background_screen_check_late,
        SetupIssue.BACKGROUND_SCREEN_PROBE_FAILED to R.string.setup_issue_background_screen_unavailable,
        SetupIssue.BACKGROUND_SCREEN_CREATE_FAILED to R.string.setup_issue_background_screen_unavailable,
    )
