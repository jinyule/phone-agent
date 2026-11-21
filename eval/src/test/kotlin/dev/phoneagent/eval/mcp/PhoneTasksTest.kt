package dev.phoneagent.eval.mcp

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.TurnEndReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** The phone's task-level tools as the computer calls them, against a mock server. */
@Timeout(30)
@Suppress("InjectDispatcher") // Real sockets: the client blocks on real IO threads.
class PhoneTasksTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val tasks = PhoneTasks(McpClient(server.url("/mcp"), JvmPhone.TOKEN, JvmPhone.HTTP, Dispatchers.IO))

    @AfterEach
    fun stop() {
        server.close()
    }

    private fun sent(): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "no request" }

    private fun RecordedRequest.params(): JsonObject =
        Json
            .parseToJsonElement(checkNotNull(body).utf8())
            .jsonObject
            .getValue("params")
            .jsonObject

    /** The phone answers the next call with [report] as its one text block, or as an error when [isError]. */
    private fun answers(
        report: String,
        isError: Boolean = false,
    ) {
        val result =
            buildJsonObject {
                put("resultType", "complete")
                put(
                    "content",
                    Json.parseToJsonElement("""[{"type":"text","text":${JsonPrimitive(report)}}]"""),
                )
                put("isError", isError)
            }
        server.enqueue(
            MockResponse
                .Builder()
                .addHeader("Content-Type", "application/json")
                .body("""{"jsonrpc":"2.0","id":${++answered},"result":$result}""")
                .build(),
        )
    }

    /** The answers queued so far: the client numbers its requests from 1. */
    private var answered = 0

    private fun report(
        state: String = "running",
        taskId: String = "pc-1",
        turnEnd: String = "null",
        answer: String = "null",
        more: String = "",
    ): String =
        """{"taskId":"$taskId","state":"$state","waitingFor":null,"stopCause":null,"turnEnd":$turnEnd,""" +
            """"answer":$answer,"steps":2,"requests":3,"startedAt":1000,"updatedAt":4000$more}"""

    @Test
    fun `task_run sends the prompt and whom it runs for, and returns the report`() {
        answers(report())
        val started = runBlocking { tasks.run("打开设置", unattended = true) }
        assertEquals(
            TaskReport(PC1, TaskReport.State.RUNNING, null, null, null, null, 2, 3, 1000, 4000),
            started,
        )
        val call = sent()
        assertEquals("task_run", call.headers["Mcp-Name"])
        assertEquals(
            buildJsonObject {
                put("prompt", "打开设置")
                put("unattended", true)
            },
            call.params().getValue("arguments"),
        )
    }

    @Test
    fun `task_run passes a step cap only when given one`() {
        answers(report())
        runBlocking { tasks.run("打开设置", unattended = false, maxSteps = 6) }
        assertEquals(
            buildJsonObject {
                put("prompt", "打开设置")
                put("unattended", false)
                put("maxSteps", 6)
            },
            sent().params().getValue("arguments"),
        )
    }

    @Test
    fun `status, wait and cancel name the task, and wait its time`() {
        answers(report(state = "done", turnEnd = "\"COMPLETED\"", answer = "\"Android 16\""))
        answers(report(state = "waiting_for_user", more = ""","timedOut":false"""))
        answers(report(state = "stopped"))
        val done = runBlocking { tasks.status(PC1) }
        val waiting = runBlocking { tasks.await(PC1, 5_000) }
        val stopped = runBlocking { tasks.cancel(PC1) }
        assertEquals(
            listOf(
                TaskReport.State.DONE,
                TaskReport.State.WAITING_FOR_USER,
                TaskReport.State.STOPPED,
            ),
            listOf(done, waiting, stopped).map {
                it.state
            },
        )
        assertEquals(listOf(TurnEndReason.COMPLETED, "Android 16"), listOf(done.turnEnd, done.answer))
        assertNull(done.timedOut)
        assertEquals(false, waiting.timedOut)
        val calls = List(3) { sent() }
        assertEquals(listOf("task_status", "task_wait", "task_cancel"), calls.map { it.headers["Mcp-Name"] })
        val pc1 = buildJsonObject { put("taskId", "pc-1") }
        assertEquals(pc1, calls[0].params().getValue("arguments"))
        assertEquals(
            buildJsonObject {
                put("taskId", "pc-1")
                put("timeoutMs", 5_000)
            },
            calls[1].params().getValue("arguments"),
        )
        assertEquals(pc1, calls[2].params().getValue("arguments"))
    }

    @Test
    fun `the phone waits one to sixty seconds, never longer or shorter`() {
        for (timeout in listOf(999L, 60_001L)) {
            assertThrows<IllegalArgumentException> { runBlocking { tasks.await(PC1, timeout) } }
        }
        assertEquals(0, server.requestCount)
        answers(report())
        answers(report())
        runBlocking { tasks.await(PC1, 1_000) }
        runBlocking { tasks.await(PC1, 60_000) }
    }

    @Test
    fun `a report of another task is not an answer`() {
        answers(report(taskId = "pc-2"))
        val failure = assertThrows<McpException> { runBlocking { tasks.status(PC1) } }
        assertEquals("task_status answered for another task", failure.message)
    }

    @Test
    fun `a refusal carries the phone's text`() {
        answers("手机上正在进行另一个任务，等它结束再试。", isError = true)
        val refused = assertThrows<TaskToolRefused> { runBlocking { tasks.run("打开设置", unattended = true) } }
        assertEquals("task_run", refused.tool)
        assertEquals("手机上正在进行另一个任务，等它结束再试。", refused.text)
    }
}

private val PC1 = TaskId("pc-1")
