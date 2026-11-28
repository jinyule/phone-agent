package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientRig
import dev.phoneagent.core.protocol.FakePhone
import dev.phoneagent.core.protocol.Implementation
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.protocol.TaskRunOutcome
import dev.phoneagent.core.protocol.TaskRunRequest
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.testing.FakeTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The task-level tools on a real loopback socket, on the same `/mcp` as the tools of the
 * computer's tool task: answered from the phone's tasks, never queued in that task.
 */
@Suppress("InjectDispatcher") // Real sockets: the server and the clients need real threads.
class TaskRoutingTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    /** What failed in the servers' scope, unanswered. */
    private val failures = ConcurrentLinkedQueue<Throwable>()
    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> failures += e })
    private val servers = mutableListOf<ToolServer>()

    /** The sockets [serve] bound, closed after each test whether or not a server took them. */
    private val sockets = mutableListOf<ServerSocket>()
    private val phone = FakePhone()
    private val read = FakeTool("phone_read")
    private val client = ClientRig(scope, listOf(read))

    /** Closes what the test opened, then waits, bounded, for everything left in [scope] to end. */
    @AfterEach
    fun stop() {
        servers.forEach(ToolServer::close)
        sockets.forEach(ServerSocket::close)
        scope.cancel()
        runBlocking { withTimeout(CLOSE_LIMIT_MS) { scope.coroutineContext.job.join() } }
    }

    /**
     * A started server whose task-level calls reach [phoneTasks]; its port. The port is one the
     * system picks, bound here and handed to the server, so nothing else can take it in between.
     */
    private fun serve(phoneTasks: PhoneTasks? = phone): Int {
        val socket = ServerSocket(0, BACKLOG, loopback).also { sockets += it }
        val rig = HttpRig(scope, client, ToolServerConfig(port = socket.localPort), phoneTasks = phoneTasks)
        val io = Dispatchers.IO.limitedParallelism(rig.config.threads)
        val host = ToolServer.Host(rig.time, io, ToolServerEvents(), { socket })
        val server = ToolServer(rig.config, rig.tokens, rig.dispatcher, client.tasks, host, phoneTasks)
        servers += server
        return server.start(scope).port
    }

    /**
     * [request] on a new connection, read until the server closes it, within [EXCHANGE_LIMIT_NS];
     * with [done] the client says it sent all (an answer that is no stream then closes it).
     */
    private fun exchange(
        port: Int,
        request: String,
        done: Boolean = false,
    ): Http.Answer =
        Socket(loopback, port).use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.getOutputStream().write(
                request.replace("Host: 127.0.0.1:${Http.PORT}", "Host: 127.0.0.1:$port").toByteArray(),
            )
            if (done) socket.shutdownOutput()
            val until = System.nanoTime() + EXCHANGE_LIMIT_NS
            val read = ByteArrayOutputStream()
            val chunk = ByteArray(CHUNK)
            var n = 0
            while (n >= 0) {
                check(System.nanoTime() < until) { "the server kept the connection open" }
                n = socket.getInputStream().read(chunk)
                if (n > 0) read.write(chunk, 0, n)
            }
            Http.answers(read.toString(Charsets.UTF_8)).single()
        }

    /** A new connection that has sent [request] and reads nothing yet. */
    private fun open(
        port: Int,
        request: String,
    ): Socket =
        Socket(loopback, port).also {
            it.soTimeout = SOCKET_TIMEOUT_MS
            it.getOutputStream().write(
                request.replace("Host: 127.0.0.1:${Http.PORT}", "Host: 127.0.0.1:$port").toByteArray(),
            )
        }

    private fun Http.Answer.result(): JsonObject = events().single().getValue("result").jsonObject

    private fun JsonObject.isError(): Boolean = getValue("isError").jsonPrimitive.content == "true"

    private fun JsonObject.report(): TaskReport {
        val text =
            getValue("content")
                .jsonArray
                .single()
                .jsonObject
                .getValue("text")
                .jsonPrimitive.content
        assertEquals(getValue("structuredContent").jsonObject.toString(), text, "the text is the structured report")
        return TaskReport.decode(text)
    }

    @Test
    @Timeout(TEST_TIMEOUT_S)
    fun `one endpoint lists the tool task's tools, then the task-level tools`() {
        val port = serve()
        val listed =
            exchange(port, Http.list(extra = listOf("Connection" to "close")))
                .json()
                .getValue("result")
                .jsonObject
                .getValue("tools")
                .jsonArray
                .map {
                    it.jsonObject
                        .getValue("name")
                        .jsonPrimitive.content
                }
        assertEquals(listOf("phone_read", TaskTools.RUN, TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL), listed)
    }

    @Test
    @Timeout(TEST_TIMEOUT_S)
    fun `task-level calls reach the phone's tasks and open no tool task, which the other tools still do`() {
        val port = serve()
        phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Running(1, 1)))

        val started = exchange(port, Http.call(TaskTools.RUN, """{"prompt":"打开设置"}""")).result()
        assertFalse(started.isError(), started.toString())
        assertEquals(TaskId("t1"), started.report().taskId)
        assertEquals(listOf(TaskRunRequest("打开设置", unattended = false, maxSteps = null)), phone.runs)

        val status = exchange(port, Http.call(TaskTools.STATUS, """{"taskId":"t1"}""", id = 2)).result()
        assertEquals(TaskReport.State.RUNNING, status.report().state)
        val waited = exchange(port, Http.call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":1000}""", id = 3)).result()
        assertEquals(true, waited.report().timedOut)
        val cancelled = exchange(port, Http.call(TaskTools.CANCEL, """{"taskId":"t1"}""", id = 4)).result()
        assertEquals(TaskReport.Stop.USER, cancelled.report().stopCause)
        assertEquals(1, phone.cancels)

        assertEquals(0, client.launches.size, "no tool task opened")
        assertNull(client.tasks.latest.value)

        val tool = exchange(port, Http.call("phone_read", id = 5)).result()
        assertFalse(tool.isError(), tool.toString())
        assertEquals(1, read.calls.size)
        assertEquals(1, client.launches.size, "the tool task opened for its own tool")
    }

    @Test
    @Timeout(TEST_TIMEOUT_S)
    fun `a task-level name is no task-level call without the phone's tasks`() {
        val port = serve(phoneTasks = null)
        val answer = exchange(port, Http.call(TaskTools.RUN, """{"prompt":"a"}"""), done = true)
        assertTrue("error" in answer.json(), answer.body)
        assertEquals(emptyList<TaskRunRequest>(), phone.runs)
        assertEquals(0, client.launches.size)
    }

    @Test
    @Timeout(TEST_TIMEOUT_S)
    fun `closing the server cancels a task_run under way and ends a task_wait`() {
        val task = phone.task("t1", Phase.Running(1, 1))
        val entered = CompletableDeferred<Job>()
        val cancelled = CompletableDeferred<Unit>()
        phone.gate = {
            entered.complete(currentCoroutineContext().job)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val port = serve()
        open(port, Http.call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":60000}""")).use { _ ->
            open(port, Http.call(TaskTools.RUN, """{"prompt":"a"}""", id = 2)).use { _ ->
                val run =
                    runBlocking {
                        withTimeout(CLOSE_LIMIT_MS) {
                            task.phaseFlow.subscriptionCount.first { it == 1 }
                            entered.await()
                        }
                    }
                servers.single().close()
                assertTrue(run.isCancelled, "the run inside PhoneTasks.run is cancelled once close returns")
                runBlocking {
                    assertNotNull(withTimeoutOrNull(CLOSE_LIMIT_MS) { cancelled.await() }, "the run's cleanup ran")
                    assertNotNull(
                        withTimeoutOrNull(CLOSE_LIMIT_MS) { task.phaseFlow.subscriptionCount.first { it == 0 } },
                        "the wait ended",
                    )
                }
                assertEquals(emptyList<TaskRunRequest>(), phone.runs)
            }
        }
    }

    @Test
    @Timeout(TEST_TIMEOUT_S)
    fun `a phone that fails to stop the task answers an internal error, and nothing reaches the server's scope`() {
        phone.task("t9", Phase.Running(1, 1)).cancelGate = { throw IOException("stop not recorded") }
        val port = serve()
        val answer = exchange(port, Http.call(TaskTools.CANCEL, """{"taskId":"t9"}"""))
        val events = answer.events()
        assertEquals(1, events.size, answer.body)
        assertEquals(
            INTERNAL_ERROR,
            events
                .single()
                .getValue("error")
                .jsonObject
                .getValue("code")
                .jsonPrimitive.int,
        )
        assertEquals(emptyList<String>(), failures.map { it.javaClass.name })
    }

    @Test
    fun `the server checks the tools the dispatcher took, not the caller's list changed since`() {
        val own = McpTool.of(read)
        val tasks = TaskTools.listed(client.config)

        fun dispatcher(listed: List<McpTool>) = McpDispatcher(listed, "", Implementation("phoneagent", "test"))

        fun server(
            dispatcher: McpDispatcher,
            withPhone: Boolean,
        ) = ToolServer(
            ToolServerConfig(),
            TokenDigest(TokenDigest.digestOf(Http.TOKEN)),
            dispatcher,
            client.tasks,
            phoneTasks = phone.takeIf { withPhone },
        )

        val emptied = (listOf(own) + tasks).toMutableList()
        val listing = dispatcher(emptied)
        emptied.clear()
        val listed = assertThrows<IllegalArgumentException> { server(listing, withPhone = false) }
        assertTrue("task-level" in listed.message.orEmpty())
        server(listing, withPhone = true).close()
        val replaced = (listOf(own) + TaskTools.listed(ClientConfig(maxWaitMs = 120_000))).toMutableList()
        val otherSettings = dispatcher(replaced)
        replaced.subList(1, replaced.size).clear()
        replaced += tasks
        val other = assertThrows<IllegalArgumentException> { server(otherSettings, withPhone = true) }
        assertTrue("task-level" in other.message.orEmpty())
    }

    @Test
    fun `the dispatcher lists the task-level tools last, for the tasks' settings, only with phone tasks`() {
        val own = McpTool.of(read)
        val tasks = TaskTools.listed(client.config)
        val config = ToolServerConfig()

        fun server(
            listed: List<McpTool>,
            withPhone: Boolean,
        ) = ToolServer(
            config,
            TokenDigest(TokenDigest.digestOf(Http.TOKEN)),
            McpDispatcher(listed, "", Implementation("phoneagent", "test")),
            client.tasks,
            phoneTasks = phone.takeIf { withPhone },
        )

        server(listOf(own), withPhone = false).close()
        server(listOf(own) + tasks, withPhone = true).close()
        val wrong =
            mapOf(
                "listed without the phone's tasks" to (listOf(own) + tasks to false),
                "one listed without the phone's tasks" to (listOf(own, tasks.first()) to false),
                "not listed with them" to (listOf(own) to true),
                "listed first" to (tasks + own to true),
                "one missing" to (listOf(own) + tasks.drop(1) to true),
                "listed for other settings" to
                    (listOf(own) + TaskTools.listed(ClientConfig(maxWaitMs = 120_000)) to true),
            )
        for ((label, case) in wrong) {
            val failed = assertThrows<IllegalArgumentException>(label) { server(case.first, case.second) }
            assertTrue("task-level" in failed.message.orEmpty(), label)
        }
    }
}

private const val SOCKET_TIMEOUT_MS = 20_000
private const val EXCHANGE_LIMIT_NS = 30_000_000_000L
private const val CHUNK = 4096
private const val BACKLOG = 16
private const val TEST_TIMEOUT_S = 60L
private const val CLOSE_LIMIT_MS = 20_000L
private const val INTERNAL_ERROR = -32603
