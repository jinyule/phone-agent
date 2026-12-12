package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.mcp.TASK_WAIT_MS
import dev.phoneagent.eval.mcp.TaskTools

/**
 * Answers from a script: [next] queues the reports, in the order the calls ask for them; [calls]
 * records each call with the task it names. A wait outside [TASK_WAIT_MS] is refused, as the phone's
 * tools refuse it, and noted in [refusedWaits]; with [throwOnRefused] off it is only noted, and
 * answered, so a cell can assert there was none.
 */
internal class FakeTaskTools : TaskTools {
    private val reports = ArrayDeque<TaskReport>()
    val calls = mutableListOf<String>()
    var onRun: () -> Unit = {}
    var onAwait: () -> Unit = {}
    var onCancel: () -> Unit = {}

    /** The waits asked for outside [TASK_WAIT_MS], in order. */
    val refusedWaits = mutableListOf<Long>()

    /** Whether a wait outside [TASK_WAIT_MS] throws, as the phone's tools refuse it. */
    var throwOnRefused = true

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
        if (timeoutMs !in TASK_WAIT_MS) {
            refusedWaits += timeoutMs
            require(!throwOnRefused) { "the phone waits $TASK_WAIT_MS ms, not $timeoutMs" }
        }
        onAwait()
        return answer("await ${taskId.value} $timeoutMs")
    }

    override suspend fun cancel(taskId: TaskId): TaskReport {
        onCancel()
        return answer("cancel ${taskId.value}")
    }
}
