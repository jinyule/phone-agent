package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.mcp.TASK_WAIT_MS
import dev.phoneagent.eval.mcp.TaskTools

/**
 * Answers from a script: [next] queues the reports, in the order the calls ask for them; [calls]
 * records each call with the task it names. A wait outside [TASK_WAIT_MS] is refused, as the phone's
 * tools refuse it.
 */
internal class FakeTaskTools : TaskTools {
    private val reports = ArrayDeque<TaskReport>()
    val calls = mutableListOf<String>()
    var onRun: () -> Unit = {}
    var onAwait: () -> Unit = {}
    var onCancel: () -> Unit = {}

    fun next(report: TaskReport) {
        reports.addLast(report)
    }

    private fun answer(call: String): TaskReport {
        calls += call
        return reports.removeFirst()
    }

    override suspend fun run(
        prompt: String,
        unattended: Boolean,
        maxSteps: Int?,
    ): TaskReport {
        onRun()
        return answer("run $prompt $unattended $maxSteps")
    }

    override suspend fun status(taskId: TaskId): TaskReport = answer("status ${taskId.value}")

    override suspend fun await(
        taskId: TaskId,
        timeoutMs: Long,
    ): TaskReport {
        require(timeoutMs in TASK_WAIT_MS) { "the phone waits $TASK_WAIT_MS ms, not $timeoutMs" }
        onAwait()
        return answer("await ${taskId.value} $timeoutMs")
    }

    override suspend fun cancel(taskId: TaskId): TaskReport {
        onCancel()
        return answer("cancel ${taskId.value}")
    }
}
