package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.eval.mcp.McpException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Stopping the phone's task of a mode A run: `task_cancel`, then `task_status` to see it ended. */
class PhoneTaskStopTest {
    private val tools = FakeTaskTools()

    @Test
    fun `the phone's task is cancelled, and the report read after it is the one returned`() {
        val stopped = report(TaskReport.State.STOPPED, TaskReport.Stop.USER)
        tools.next(report(TaskReport.State.RUNNING))
        tools.next(stopped)
        assertEquals(stopped, runBlocking { tools.stopper().stop(TASK) })
        assertEquals(listOf("cancel $TASK", "status $TASK"), tools.calls)
    }

    @Test
    fun `a task that still runs after the cancel is an error`() {
        tools.next(report(TaskReport.State.STOPPED, TaskReport.Stop.USER))
        tools.next(report(TaskReport.State.RUNNING))
        val failure = assertThrows<McpException> { runBlocking { tools.stopper().stop(TASK) } }
        assertEquals("the phone's task $TASK still runs after task_cancel", failure.message)
    }

    private fun report(
        state: TaskReport.State,
        cause: TaskReport.Stop? = null,
    ) = TaskReport(TASK, state, null, cause, null, null, STEPS, STEPS, START, START, null)

    private companion object {
        val TASK = TaskId("phone-task-1")
        const val STEPS = 3
        const val START = 1_000L
    }
}
