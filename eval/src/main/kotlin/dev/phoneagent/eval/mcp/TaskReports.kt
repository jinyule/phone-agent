package dev.phoneagent.eval.mcp

import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.protocol.TaskReport

/**
 * The phone's report on a task in [result] of the task tool [tool] (`task_run`, `task_status`,
 * `task_wait`, `task_cancel`): its one text block, read with [TaskReport.decode], which reads past
 * fields a later phone adds. A result marked as an error is [TaskToolRefused] with the phone's
 * text. Any other shape, and a report that breaks its rules (a wait only while waiting for the
 * user, a stop cause only when stopped, counts not negative), is an [McpException] that says what
 * is wrong, never what the report held: a decoding failure's message quotes its input, so only its
 * class is named.
 */
internal fun reportOf(
    tool: String,
    result: CallToolResult,
): TaskReport {
    val text = (result.content.singleOrNull() as? ContentBlock.Text)?.text
    if (result.isError) throw TaskToolRefused(tool, text ?: "no text")
    if (text == null) wrong(tool, "without one text block")
    val report =
        try {
            TaskReport.decode(text)
        } catch (ignoredQuoting: IllegalArgumentException) {
            // Its message quotes the report: only its class is told.
            wrong(tool, "with a report that is not one (${ignoredQuoting.javaClass.simpleName})")
        }
    broken(report)?.let { wrong(tool, "with a report that breaks its rules: $it") }
    return report
}

/** Whether the task's run is over for now: done, idle or stopped. */
internal val TaskReport.ended: Boolean
    get() = state == TaskReport.State.DONE || state == TaskReport.State.IDLE || state == TaskReport.State.STOPPED

/** The first rule [report] breaks, `null` when it keeps them all. */
private fun broken(report: TaskReport): String? =
    when {
        report.waitingFor != null && report.state != TaskReport.State.WAITING_FOR_USER -> "waitingFor while not waiting"
        report.stopCause != null && report.state != TaskReport.State.STOPPED -> "stopCause while not stopped"
        report.steps < 0 || report.requests < 0 -> "negative counts"
        else -> null
    }

/** [tool] answered [how]: an [McpException]. */
private fun wrong(
    tool: String,
    how: String,
): Nothing = throw McpException("$tool answered $how")

/** A task tool refused the call (`isError`): [text] is the phone's reason, meant for the computer. */
internal class TaskToolRefused(
    val tool: String,
    val text: String,
) : McpException("$tool refused: $text")
