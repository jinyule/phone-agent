package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.eval.device.DeviceStateException
import dev.phoneagent.eval.device.ServerState
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.mcp.TaskTools
import dev.phoneagent.eval.mcp.ended

/**
 * The phone's task slot as [server]'s status and [tools] read it: free once the server is not paused
 * (the phone's user asked the computer to stop) and the task of the run before, if any, no longer
 * runs (`task_status`).
 */
internal class PhoneTaskSlot(
    private val server: ToolServer,
    private val tools: TaskTools,
) : TaskSlot {
    override suspend fun check(last: TaskId?) {
        if (server.status().state == ServerState.PAUSED) throw DeviceStateException("the tool server is paused")
        val report = last?.let { tools.status(it) }
        if (report != null && !report.ended) {
            throw DeviceStateException("the phone's task ${report.taskId.value} is ${report.state.name.lowercase()}")
        }
    }
}
