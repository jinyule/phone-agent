package dev.phoneagent.app.ui.chat

import androidx.annotation.StringRes
import dev.phoneagent.app.R
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TaskStatus
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import dev.phoneagent.core.session.StopCause

/** Why a confirmation is asked. */
@StringRes
internal fun reasonText(reason: ConfirmReason): Int =
    when (reason) {
        ConfirmReason.SPEND -> R.string.confirm_spend
        ConfirmReason.OUTWARD -> R.string.confirm_outward
        ConfirmReason.DELETE -> R.string.confirm_delete
        ConfirmReason.SETTINGS -> R.string.confirm_settings
        ConfirmReason.FIRST_IN_APP -> R.string.confirm_first_in_app
        ConfirmReason.REQUESTED_BY_MODEL -> R.string.confirm_requested
    }

/** What the user is asked to do in a handoff. */
@StringRes
internal fun kindText(kind: HandoffKind): Int =
    when (kind) {
        HandoffKind.LOGIN -> R.string.handoff_kind_login
        HandoffKind.PASSWORD -> R.string.handoff_kind_password
        HandoffKind.CAPTCHA -> R.string.handoff_kind_captcha
        HandoffKind.PAYMENT -> R.string.handoff_kind_payment
        HandoffKind.SECURE_PAGE -> R.string.handoff_kind_secure_page
        HandoffKind.CHOOSE -> R.string.handoff_kind_choose
        HandoffKind.OTHER -> R.string.handoff_kind_other
    }

/**
 * Why a run stopped; when the task [continues] (the next command goes into it,
 * `TaskView.takesCommands`), each also says that the next message continues it. Otherwise the
 * composer's hint or the problem shown says what the next message does.
 */
@StringRes
internal fun stopText(
    cause: StopCause,
    continues: Boolean = true,
): Int =
    if (continues) {
        when (cause) {
            StopCause.USER -> R.string.stopped_user
            StopCause.SHUTDOWN -> R.string.stopped_shutdown
            StopCause.LIMIT -> R.string.stopped_limit
            StopCause.ERROR -> R.string.stopped_error
            StopCause.SERVER_CLOSED -> R.string.stopped_server_closed
        }
    } else {
        when (cause) {
            StopCause.USER -> R.string.stopped_user_short
            StopCause.SHUTDOWN -> R.string.stopped_shutdown_short
            StopCause.LIMIT -> R.string.stopped_limit_short
            StopCause.ERROR -> R.string.stopped_error_short
            StopCause.SERVER_CLOSED -> R.string.stopped_server_closed_short
        }
    }

/** Why a task has no agent display and would run on the main display. */
@StringRes
internal fun mainReasonText(reason: SurfaceUnavailableReason): Int =
    when (reason) {
        SurfaceUnavailableReason.API_TOO_OLD -> R.string.main_reason_api_too_old
        SurfaceUnavailableReason.PRIVILEGE_NOT_READY -> R.string.main_reason_not_ready
        SurfaceUnavailableReason.PROBE_FAILED -> R.string.main_reason_probe_failed
        SurfaceUnavailableReason.CREATE_FAILED -> R.string.main_reason_create_failed
    }

/** An answer to a question before a task starts, on its button. */
@StringRes
internal fun startOptionText(option: StartOption): Int =
    when (option) {
        StartOption.CONTINUE -> R.string.start_continue
        StartOption.CANCEL -> R.string.start_cancel
    }

/** What kept a command from reaching a task, or ended its run. */
@StringRes
internal fun problemText(problem: TaskProblem): Int =
    when (problem) {
        TaskProblem.NO_MODEL -> R.string.task_problem_no_model
        TaskProblem.KEY_MISSING -> R.string.task_problem_key_missing
        TaskProblem.STORAGE -> R.string.task_problem_storage
        TaskProblem.STILL_SAVING -> R.string.task_problem_still_saving
        TaskProblem.UNEXPECTED -> R.string.task_problem_unexpected
        TaskProblem.DISPLAY_LOST -> R.string.task_problem_display_lost
        TaskProblem.SIGNING_IN -> R.string.task_problem_signing_in
        TaskProblem.SIGN_IN_NEEDED -> R.string.task_problem_sign_in_needed
        TaskProblem.PLAN_DISABLED -> R.string.task_problem_plan_disabled
        TaskProblem.SIGN_IN_UNREADABLE -> R.string.task_problem_sign_in_unreadable
    }

/**
 * The problems the chat shows of [view], oldest first: its problem, after the loss of the task's
 * agent display when another problem came since ([TaskView.displayLost]). The loss's says that the
 * next message starts a new task, which holds whatever problem comes after it, until a new task is
 * started. So it is shown with no problem too, unless a message is on its way ([TaskView.queued]:
 * sending clears the problem, and that message starts the new task); a stop that drops the message
 * brings it back.
 */
internal fun shownProblems(view: TaskView): List<TaskProblem> {
    val problem =
        view.problem ?: return listOfNotNull(TaskProblem.DISPLAY_LOST.takeIf { view.displayLost && view.queued == 0 })
    return if (view.displayLost && problem != TaskProblem.DISPLAY_LOST) {
        listOf(TaskProblem.DISPLAY_LOST, problem)
    } else {
        listOf(problem)
    }
}

/**
 * What the chat's status row says while the task is [status], `null` for nothing. A wait is told
 * in the words of the task's notification (`TaskService.textOf`).
 */
@StringRes
internal fun taskStatusText(status: TaskStatus): Int? =
    when (status) {
        TaskStatus.IDLE -> null
        TaskStatus.STARTING -> R.string.chat_starting
        TaskStatus.WORKING -> R.string.chat_working
        TaskStatus.WAITING_ANSWER -> R.string.task_waiting_user
        TaskStatus.WAITING_HANDOFF -> R.string.task_waiting_handoff
        TaskStatus.WAITING_UNLOCK -> R.string.task_waiting_lock
    }

/**
 * What the chat's status row says of [view]: that the model request is being retried while the
 * run works on a retry (`ChatState.retrying`), else [taskStatusText].
 */
@StringRes
internal fun statusLineText(view: TaskView): Int? =
    if (view.retryingModel) R.string.chat_model_retrying else taskStatusText(view.status)

/** [money] as digits with two decimals (`Money.minor` is hundredths of the unit, whatever the currency). */
internal fun amountDigits(money: Money): String =
    "${money.minor / CENTS}.${(money.minor % CENTS).toString().padStart(2, '0')}"

private const val CENTS = 100
