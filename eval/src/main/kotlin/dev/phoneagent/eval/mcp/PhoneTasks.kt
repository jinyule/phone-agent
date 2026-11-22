package dev.phoneagent.eval.mcp

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.protocol.TaskTools.CANCEL
import dev.phoneagent.core.protocol.TaskTools.MIN_WAIT_MS
import dev.phoneagent.core.protocol.TaskTools.RUN
import dev.phoneagent.core.protocol.TaskTools.STATUS
import dev.phoneagent.core.protocol.TaskTools.WAIT
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The phone's task-level tools: a task run on the phone with its own main model, which the
 * computer starts, waits for, reads and cancels. Every call returns the task's [TaskReport].
 */
internal interface TaskTools {
    /**
     * `task_run`: starts a task with the user's [prompt]; [unattended] runs it with nobody to
     * answer, [maxSteps] (when given) caps its steps below the app's own limit.
     */
    suspend fun run(
        prompt: String,
        unattended: Boolean,
        maxSteps: Int? = null,
    ): TaskReport

    /** `task_status` of [taskId]. */
    suspend fun status(taskId: TaskId): TaskReport

    /**
     * `task_wait` of [taskId]: returns once the task no longer runs (done, idle, stopped or waiting
     * for the user) or [timeoutMs] (in [TASK_WAIT_MS]) ran out.
     */
    suspend fun await(
        taskId: TaskId,
        timeoutMs: Long,
    ): TaskReport

    /** `task_cancel` of [taskId]: stops it and returns once it stopped. */
    suspend fun cancel(taskId: TaskId): TaskReport
}

/**
 * [TaskTools] over [client]: each report read by [reportOf]; a refusal is [TaskToolRefused], any
 * other failure an [McpException], and a report about another task than the one asked about is one too.
 */
internal class PhoneTasks(
    private val client: McpClient,
) : TaskTools {
    override suspend fun run(
        prompt: String,
        unattended: Boolean,
        maxSteps: Int?,
    ): TaskReport =
        call(
            RUN,
            buildJsonObject {
                put("prompt", prompt)
                put("unattended", unattended)
                maxSteps?.let { put("maxSteps", it) }
            },
        )

    override suspend fun status(taskId: TaskId): TaskReport = call(STATUS, task(taskId), taskId)

    override suspend fun await(
        taskId: TaskId,
        timeoutMs: Long,
    ): TaskReport {
        require(timeoutMs in TASK_WAIT_MS) { "the phone waits $TASK_WAIT_MS ms, not $timeoutMs" }
        return call(
            WAIT,
            buildJsonObject {
                put("taskId", taskId.value)
                put("timeoutMs", timeoutMs)
            },
            taskId,
        )
    }

    override suspend fun cancel(taskId: TaskId): TaskReport = call(CANCEL, task(taskId), taskId)

    /** [tool]'s report; when it was asked about [taskId], a report of another task is an [McpException]. */
    private suspend fun call(
        tool: String,
        arguments: JsonObject,
        taskId: TaskId? = null,
    ): TaskReport {
        val report = reportOf(tool, client.call(tool, arguments))
        if (taskId != null && report.taskId != taskId) throw McpException("$tool answered for another task")
        return report
    }

    private fun task(taskId: TaskId): JsonObject = buildJsonObject { put("taskId", taskId.value) }
}

/** How long `task_wait` may wait, in milliseconds: up to what a phone with the default settings allows. */
internal val TASK_WAIT_MS: LongRange = MIN_WAIT_MS..ClientConfig.DEFAULT_MAX_WAIT_MS
