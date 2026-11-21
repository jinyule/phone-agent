package dev.phoneagent.eval.mcp

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.protocol.TaskRunRequest
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows

/** The task-level tools as the computer calls them, served by core's real ToolServer in this JVM. */
@Timeout(30)
class PhoneTasksServerTest {
    private val phone = JvmPhoneTasks()
    private val jvm = JvmPhone(phoneTasks = phone)
    private val tasks = PhoneTasks(jvm.client())

    @AfterEach
    fun close() {
        jvm.close()
    }

    @Test
    fun `a task is run, read, waited for and cancelled through the phone's own tools`() {
        val started = runBlocking { tasks.run("打开设置", unattended = true, maxSteps = 6) }
        val id = TaskId("run-1")
        assertEquals(listOf(id, TaskReport.State.RUNNING), listOf(started.taskId, started.state))
        assertEquals(listOf(TaskRunRequest("打开设置", unattended = true, maxSteps = 6)), phone.runs)
        phone.phase(1).value = Phase.Done
        assertEquals(TaskReport.State.DONE, runBlocking { tasks.status(id) }.state)
        val waited = runBlocking { tasks.await(id, 1_000) }
        assertEquals(listOf(TaskReport.State.DONE, false), listOf(waited.state, waited.timedOut))
        val cancelled = runBlocking { tasks.cancel(id) }
        assertEquals(
            listOf(TaskReport.State.STOPPED, TaskReport.Stop.USER),
            listOf(cancelled.state, cancelled.stopCause),
        )
    }

    @Test
    fun `a task the phone does not know is refused with the phone's text`() {
        val refused = assertThrows<TaskToolRefused> { runBlocking { tasks.status(TaskId("run-9")) } }
        assertEquals("task_status", refused.tool)
    }
}
