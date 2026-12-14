package dev.phoneagent.eval.mcp

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.protocol.TaskReport
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A phone task's report as the computer reads it from a task tool's result. */
class TaskReportsTest {
    private fun result(
        vararg blocks: ContentBlock,
        isError: Boolean = false,
    ) = CallToolResult(blocks.toList(), isError, JsonObject(emptyMap()))

    private fun text(json: String) = result(ContentBlock.Text(json))

    /** A report of `pc-1` in [state], with [fields] (raw JSON values) in place of the defaults. */
    private fun report(
        state: String = "running",
        vararg fields: Pair<String, String>,
    ): String {
        val all =
            linkedMapOf(
                "taskId" to "\"pc-1\"",
                "state" to "\"$state\"",
                "waitingFor" to "null",
                "stopCause" to "null",
                "turnEnd" to "null",
                "answer" to "null",
                "steps" to "2",
                "requests" to "3",
                "startedAt" to "1000",
                "updatedAt" to "4000",
            )
        all.putAll(fields)
        return all.entries.joinToString(",", "{", "}") { (key, value) -> "\"$key\":$value" }
    }

    private fun broken(result: CallToolResult): String =
        "${assertThrows<McpException> { reportOf("task_status", result) }.message}"

    @Test
    fun `a report reads as the phone wrote it`() {
        val written =
            TaskReport(
                TaskId("pc-1"),
                TaskReport.State.WAITING_FOR_USER,
                TaskReport.Waiting.CONFIRM,
                null,
                null,
                null,
                2,
                3,
                1000,
                4000,
            )
        assertEquals(written, reportOf("task_wait", text(written.encode())))
    }

    @Test
    fun `only done, idle and stopped are ended`() {
        val ended =
            TaskReport.State.entries.associateWith {
                val wire = if (it == TaskReport.State.WAITING_FOR_USER) "waiting_for_user" else it.name.lowercase()
                reportOf("t", text(report(wire))).ended
            }
        assertEquals(
            mapOf(
                TaskReport.State.RUNNING to false,
                TaskReport.State.WAITING_FOR_USER to false,
                TaskReport.State.DONE to true,
                TaskReport.State.IDLE to true,
                TaskReport.State.STOPPED to true,
            ),
            ended,
        )
    }

    @Test
    fun `fields a later phone adds are read past`() {
        val report = reportOf("t", text(report("running", "maxSteps" to "6")))
        assertEquals(TaskId("pc-1"), report.taskId)
    }

    @Test
    fun `a report that breaks its rules is broken, and says which`() {
        val cells =
            mapOf(
                report("running", "waitingFor" to "\"confirm\"") to "waitingFor while not waiting",
                report("running", "stopCause" to "\"user\"") to "stopCause while not stopped",
                report("running", "steps" to "-1") to "negative counts",
                report("running", "requests" to "-1") to "negative counts",
                report("running", "taskId" to "\" \"") to "not one",
            )
        for ((json, rule) in cells) {
            val message = broken(text(json))
            assertTrue(rule in message, message)
        }
    }

    @Test
    fun `the rules let a wait and a stop cause through where they belong`() {
        val waiting = reportOf("t", text(report("waiting_for_user", "waitingFor" to "\"handoff\"")))
        assertEquals(TaskReport.Waiting.HANDOFF, waiting.waitingFor)
        val stopped = reportOf("t", text(report("stopped", "stopCause" to "\"limit\"")))
        assertEquals(TaskReport.Stop.LIMIT, stopped.stopCause)
        assertEquals(0, reportOf("t", text(report("running", "steps" to "0", "requests" to "0"))).steps)
    }

    @Test
    fun `anything but one text block of a report is broken, without repeating it`() {
        val missing = broken(text("""{"taskId":"pc-1","state":"running","secret":"屏幕上的字"}"""))
        assertTrue("not one" in missing, missing)
        assertFalse("屏幕上的字" in missing, missing)
        assertTrue("not one" in broken(text("not json")))
        assertTrue("not one" in broken(text(report("sleeping"))))
        assertTrue("one text block" in broken(result()))
        assertTrue("one text block" in broken(result(ContentBlock.Text(report()), ContentBlock.Text(report()))))
        assertTrue("one text block" in broken(result(ContentBlock.Image("AAAA", "image/png"))))
    }

    @Test
    fun `an error result is the phone's refusal, with its text or without one`() {
        val busy =
            assertThrows<TaskToolRefused> { reportOf("task_run", result(ContentBlock.Text("忙"), isError = true)) }
        assertEquals(listOf("task_run", "忙"), listOf(busy.tool, busy.text))
        assertEquals("task_run refused: 忙", busy.message)
        val bare = assertThrows<TaskToolRefused> { reportOf("task_run", result(isError = true)) }
        assertEquals("no text", bare.text)
    }
}
