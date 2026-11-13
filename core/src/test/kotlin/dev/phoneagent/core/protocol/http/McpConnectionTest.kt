@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ClientAnswer
import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientRig
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.protocol.JsonRpcError
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.PromptWithdrawn
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * One connection of the server over the real loop, in virtual time (D3, D9, D15): JSON answers and
 * keep-alive, refusals, and `tools/call` streams with their keep-alives, progress and giving up.
 */
class McpConnectionTest {
    private val texts = ClientTexts()
    private val send = FakeTool("send", risk = RiskClass.OUTWARD)
    private val gate = CompletableDeferred<Unit>()
    private val tap =
        FakeTool("phone_tap", risk = RiskClass.WRITE, timeoutMs = 60_000) { _, _ ->
            gate.await()
            ToolResult.ok("点了")
        }

    /** Asks once to confirm each `send`, with a card naming 小王 and what is sent. */
    private val confirmSends: PolicyEngine =
        mutableSetOf<String>().let { asked ->
            PolicyEngine { call, _, _ ->
                if (call.name == "send" && asked.add(call.id.value)) {
                    Verdict.Confirm(ConfirmCard(call.id, ConfirmReason.OUTWARD, "发给小王", target = "小王", content = "晚上见"))
                } else {
                    Verdict.Allow
                }
            }
        }

    private fun TestScope.rig(
        clientConfig: ClientConfig = ClientConfig(),
        config: ToolServerConfig = ToolServerConfig(),
    ): HttpRig = HttpRig(this, ClientRig(this, listOf(send, tap), policy = confirmSends, config = clientConfig), config)

    private fun TestScope.open(rig: HttpRig): Pair<FakeConnection, Job> = rig.connect(backgroundScope)

    private fun FakeConnection.answers(): List<Http.Answer> = Http.answers(written)

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    @Test
    fun `a request is answered as JSON, and the connection waits for the next one`() =
        runTest {
            val rig = rig()
            val (connection, job) = open(rig)
            connection.send(Http.list(1))
            runCurrent()
            connection.send(Http.list(2))
            runCurrent()
            val answers = connection.answers()
            assertEquals(listOf(200, 200), answers.map { it.status })
            assertEquals("application/json", answers[0].headers["content-type"])
            assertEquals(null, answers[0].headers["connection"])
            assertEquals(
                2,
                answers[1]
                    .json()
                    .getValue("id")
                    .jsonPrimitive.int,
            )

            advanceTimeBy(30.seconds)
            runCurrent()
            assertTrue(connection.closed, "idle past keep-alive")
            assertEquals(
                listOf(10.seconds, 30.seconds, 30.seconds),
                connection.timeouts,
                "the first request gets the header deadline",
            )
            assertTrue(job.isCompleted)
            assertEquals(2, connection.answers().size, "closed without a word")
        }

    @Test
    fun `a client that asks to close is answered, then closed`() =
        runTest {
            val (connection, _) = open(rig())
            connection.send(Http.list(extra = listOf("Connection" to "keep-alive, Close")))
            runCurrent()
            assertEquals("close", connection.answers().single().headers["connection"])
            assertTrue(connection.closed)
        }

    @Test
    fun `a notification is accepted without a body`() =
        runTest {
            val (connection, _) = open(rig())
            connection.send(Http.legacy("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
            runCurrent()
            val accepted = connection.answers().single()
            assertEquals(202, accepted.status)
            assertEquals("0", accepted.headers["content-length"])
            assertFalse(connection.closed)
            connection.send(
                Http.post(
                    """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                    listOf("MCP-Protocol-Version" to "2025-11-25", "Connection" to "close"),
                ),
            )
            runCurrent()
            assertEquals("close", connection.answers().last().headers["connection"])
            assertTrue(connection.closed)
        }

    @Test
    fun `a body that is not UTF-8 is a parse error`() =
        runTest {
            val (connection, _) = open(rig())
            val body = byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte())
            connection.send(Http.head(Http.BASE + ("Content-Length" to "4")).toByteArray() + body)
            runCurrent()
            val answer = connection.answers().single()
            assertEquals(400, answer.status)
            assertEquals("""{"jsonrpc":"2.0","error":{"code":-32700,"message":"Parse error"}}""", answer.body)
        }

    @Test
    fun `a refused request is answered, then what the client still sends is drained for a moment`() =
        runTest {
            val (connection, _) = open(rig())
            val body = "x".repeat(100)
            connection.send(Http.post(body, base = Http.BASE.filterNot { it.first == "Authorization" }))
            runCurrent()
            val refused = connection.answers().single()
            assertEquals(401, refused.status)
            assertEquals("Bearer", refused.headers["www-authenticate"])
            assertEquals("close", refused.headers["connection"])
            assertEquals("0", refused.headers["content-length"])
            assertTrue(connection.outputEnded)
            assertFalse(connection.closed, "draining")
            advanceTimeBy(1.seconds)
            runCurrent()
            assertTrue(connection.closed)
            assertEquals(1, connection.answers().size)
        }

    @Test
    fun `a head trickling in is refused at its deadline`() =
        runTest {
            val (connection, _) = open(rig())
            launch {
                for (b in Http.list().toByteArray()) {
                    connection.send(byteArrayOf(b))
                    delay(1.seconds)
                }
            }
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(408, connection.answers().single().status)
        }

    @Test
    fun `a body too large is refused before it is read`() =
        runTest {
            val (connection, _) = open(rig())
            val length = ToolServerConfig().maxBodyBytes + 1
            connection.send(Http.head(Http.BASE + ("Content-Length" to "$length")) + "{")
            connection.end()
            runCurrent()
            assertEquals(413, connection.answers().single().status)
            assertTrue(connection.closed)
        }

    @Test
    fun `a client that waits for 100-continue gets it before sending its body`() =
        runTest {
            val (connection, _) = open(rig())
            val (head, body) = Http.list().split("\r\n\r\n")
            connection.send("$head\r\nExpect: 100-Continue\r\n\r\n")
            runCurrent()
            assertEquals(listOf(100), connection.answers().map { it.status })
            connection.send(body)
            runCurrent()
            assertEquals(listOf(100, 200), connection.answers().map { it.status })
        }

    @Test
    fun `a request that comes before the previous one is answered closes the connection unanswered`() =
        runTest {
            val rig = rig()
            val (connection, _) = open(rig)
            connection.send(Http.list(1) + Http.list(2))
            runCurrent()
            assertEquals("", connection.written)
            assertTrue(connection.closed)

            val (calling, _) = open(rig)
            calling.send(Http.call("phone_tap", """{"reason":"点"}""") + "G")
            runCurrent()
            assertEquals("", calling.written)
            assertTrue(rig.client.launches.isEmpty(), "never queued")
        }

    @Test
    fun `a call is streamed, its answer the result in the log, then the connection closes`() =
        runTest {
            gate.complete(Unit)
            val rig = rig()
            val (connection, job) = open(rig)
            connection.send(Http.call("phone_tap", """{"reason":"点"}""", id = 5))
            runCurrent()

            val stream = connection.answers().single()
            assertEquals(200, stream.status)
            assertEquals("text/event-stream", stream.headers["content-type"])
            assertEquals("no-cache", stream.headers["cache-control"])
            assertEquals("no", stream.headers["x-accel-buffering"])
            assertEquals("close", stream.headers["connection"])
            assertEquals(null, stream.headers["content-length"])
            val record = rig.client.resultRecord("mcp-1")
            val result = CallToolResult.of(record, TaskId("pc-1")) { null }!!
            val expected = rig.dispatcher.callResult(ClientRig.call("phone_tap", id = 5), result)
            assertEquals(listOf(Json.parseToJsonElement(expected)), stream.events())
            assertEquals("event: message\ndata: $expected\n\n", stream.body)
            assertTrue(connection.closed)
            assertTrue(job.isCompleted)
        }

    @Test
    fun `while a call waits on the phone, a request with a progress token hears so, without the card`() =
        runTest {
            val rig = rig()
            val (connection, _) = open(rig)
            connection.send(Http.call("send", progress = "\"pt\""))
            runCurrent()
            advanceTimeBy(30.seconds)
            runCurrent()
            val loop = rig.client.tasks.latest.value!!
            val asked =
                rig.client
                    .events()
                    .filterIsInstance<ApprovalAsked>()
                    .single()
            assertTrue(loop.answer(asked.promptId, UserReply.Approve))
            runCurrent()

            val stream = connection.answers().single()
            val events = stream.events()
            assertEquals(3, events.size, stream.body)
            for ((i, progress) in events.take(2).withIndex()) {
                assertEquals("notifications/progress", progress.text("method"))
                val params = progress.obj("params")
                assertEquals(JsonPrimitive("pt"), params["progressToken"])
                assertEquals(JsonPrimitive(i + 1), params["progress"])
                assertEquals(texts.waitingUser, params.text("message"))
            }
            assertEquals(
                "done",
                events[2]
                    .obj("result")
                    .getValue("content")
                    .jsonArray[0]
                    .jsonObject
                    .text("text"),
            )
            for (shown in listOfNotNull(asked.card.action, asked.card.target, asked.card.content)) {
                assertFalse(shown in stream.body, shown)
            }
            assertEquals(0, stream.keepAlives())
        }

    @Test
    fun `without a progress token, or while the call runs, the stream gets keep-alives`() =
        runTest {
            val rig = rig()
            val (waiting, _) = open(rig)
            waiting.send(Http.call("send"))
            runCurrent()
            advanceTimeBy(30.seconds)
            runCurrent()
            assertEquals(2, waiting.answers().single().keepAlives())
            assertEquals(emptyList<JsonObject>(), waiting.answers().single().events())

            rig.client.tasks.latest.value!!
                .stop(StopCause.USER)
            runCurrent()
            rig.client.tasks.allow()
            val (running, _) = open(rig)
            running.send(Http.call("phone_tap", """{"reason":"点"}""", progress = "7"))
            runCurrent()
            advanceTimeBy(15.seconds)
            runCurrent()
            assertEquals(1, running.answers().single().keepAlives(), "running, not waiting")
            gate.complete(Unit)
            runCurrent()
            assertEquals(
                1,
                running
                    .answers()
                    .single()
                    .events()
                    .size,
            )
        }

    @Test
    fun `a client that leaves while its call waits gives it up`() =
        runTest {
            val rig = rig()
            val (connection, job) = open(rig)
            connection.send(Http.call("send"))
            runCurrent()
            connection.end()
            runCurrent()
            assertGivenUp(rig)
            assertTrue(connection.closed)
            assertTrue(job.isCompleted)
            assertEquals("", connection.answers().single().body, "no answer after it left")
        }

    @Test
    fun `anything the client sends while its call is streamed gives the call up`() =
        runTest {
            val rig = rig()
            val (connection, _) = open(rig)
            connection.send(Http.call("send"))
            runCurrent()
            connection.send("POST")
            runCurrent()
            assertGivenUp(rig)
            assertTrue(connection.closed)
        }

    @Test
    fun `a write stuck past its deadline gives the call up`() =
        runTest {
            val rig = rig()
            val (connection, _) = open(rig)
            connection.stuckFrom = 1
            connection.send(Http.call("send"))
            runCurrent()
            advanceTimeBy(15.seconds + 10.seconds - 1.seconds)
            runCurrent()
            assertTrue(rig.client.events().none { it is PromptWithdrawn }, "the write is stuck, not over yet")
            advanceTimeBy(1.seconds)
            runCurrent()
            assertGivenUp(rig)
            assertTrue(connection.closed)
        }

    @Test
    fun `a stream whose head cannot be written gives the call up`() =
        runTest {
            val rig = rig()
            val (connection, _) = open(rig)
            connection.stuckFrom = 0
            connection.send(Http.call("send"))
            runCurrent()
            advanceTimeBy(10.seconds)
            runCurrent()
            assertGivenUp(rig)
        }

    @Test
    fun `a legacy cancellation gives up the call streamed for that request, whose stream ends unanswered`() =
        runTest {
            val rig = rig()
            val (calling, job) = open(rig)
            calling.send(legacyCall("send", 7))
            runCurrent()
            val (other, _) = open(rig)
            other.send(legacyCancel(8))
            runCurrent()
            assertTrue(rig.client.events().none { it is PromptWithdrawn }, "another id")
            other.send(legacyCancel(7))
            runCurrent()
            assertEquals(listOf(202, 202), other.answers().map { it.status })
            assertGivenUp(rig)
            val stream = calling.answers().single()
            assertEquals(200, stream.status)
            assertEquals(emptyList<JsonObject>(), stream.events(), "a cancelled request gets no response")
            assertTrue(calling.closed)
            assertTrue(job.isCompleted)
        }

    @Test
    fun `a cancellation of an id two calls share stops neither, and a closing stream ends its own`() =
        runTest {
            val rig = rig()
            val cancelled = mutableListOf<String>()
            var calls = 0
            rig.submit = {
                val name = "call-${++calls}"
                object : ClientCall {
                    override val waitingFor: WaitReason? = null

                    override suspend fun answer(): ClientAnswer = awaitCancellation()

                    override suspend fun cancel() {
                        cancelled += name
                    }
                }
            }
            val (a, aStream) = open(rig)
            a.send(legacyCall("send", 1))
            runCurrent()
            val (b, bStream) = open(rig)
            b.send(legacyCall("phone_tap", 1))
            runCurrent()
            assertEquals(listOf(200, 200), listOf(a, b).map { it.answers().single().status }, "both streamed")
            val (other, _) = open(rig)
            other.send(legacyCancel(1))
            runCurrent()
            assertEquals(202, other.answers().single().status)
            assertEquals(emptyList<String>(), cancelled, "either may be the one meant: neither is cancelled")

            a.end()
            runCurrent()
            assertEquals(listOf("call-1"), cancelled, "A's client leaving gives A up")
            assertTrue(aStream.isCompleted)
            assertFalse(bStream.isCompleted, "B goes on")
            other.send(legacyCancel(1))
            runCurrent()
            assertEquals(listOf("call-1", "call-2"), cancelled, "B is now the only call under that id")
            assertTrue(
                b
                    .answers()
                    .single()
                    .events()
                    .isEmpty(),
            )
        }

    @Test
    fun `a legacy cancellation of a queued call ends its stream unanswered, and the call never runs`() =
        runTest {
            val rig = rig()
            val (waiting, _) = open(rig)
            waiting.send(Http.call("send"))
            runCurrent()
            val (queued, job) = open(rig)
            queued.send(legacyCall("phone_tap", 9))
            runCurrent()
            assertFalse(queued.closed, "queued behind the send")
            val (other, _) = open(rig)
            other.send(legacyCancel(9))
            runCurrent()
            assertEquals(202, other.answers().single().status)
            assertEquals(emptyList<JsonObject>(), queued.answers().single().events())
            assertTrue(queued.closed, "its stream ends at once")
            assertTrue(job.isCompleted)

            gate.complete(Unit)
            val asked =
                rig.client
                    .events()
                    .filterIsInstance<ApprovalAsked>()
                    .single()
            val latest = rig.client.tasks.latest.value!!
            assertTrue(latest.answer(asked.promptId, UserReply.Approve))
            runCurrent()
            assertEquals(1, send.calls.size)
            assertTrue(tap.calls.isEmpty(), "the call given up never runs")
            assertTrue(waiting.closed)
        }

    @Test
    fun `a call whose task cannot be opened is an internal error`() =
        runTest {
            val rig = rig()
            rig.client.storage.failWrite = true
            val (connection, _) = open(rig)
            connection.send(Http.call("phone_tap", """{"reason":"点"}"""))
            runCurrent()
            val answer = connection.answers().single()
            assertEquals(200, answer.status)
            assertEquals(
                JsonRpcError.INTERNAL_ERROR,
                answer
                    .json()
                    .obj("error")
                    .getValue("code")
                    .jsonPrimitive.int,
            )
            assertEquals("Internal error", answer.json().obj("error").text("message"))
            assertTrue(connection.closed)
        }

    @Test
    fun `a connection turned away is told to retry`() =
        runTest {
            val connection = FakeConnection()
            McpConnection(connection, rig().serving).turnAway()
            val busy = connection.answers().single()
            assertEquals(503, busy.status)
            assertEquals("1", busy.headers["retry-after"])
            assertTrue(connection.closed)
        }

    @Test
    fun `a notification with a version header naming no served version is 400, one without the header is taken`() =
        runTest {
            val (connection, _) = open(rig())
            val initialized = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
            connection.send(Http.post(initialized))
            runCurrent()
            assertEquals(202, connection.answers().single().status)
            connection.send(Http.post(initialized, listOf("MCP-Protocol-Version" to "1999-01-01")))
            runCurrent()
            val refused = connection.answers().last()
            assertEquals(400, refused.status)
            assertEquals(
                -32022,
                refused
                    .json()
                    .obj("error")
                    .getValue("code")
                    .jsonPrimitive.int,
            )
            assertEquals(setOf("jsonrpc", "error"), refused.json().keys, "no id: a notification has none")
        }

    @Test
    fun `a head the parser refuses is answered so`() =
        runTest {
            val (connection, _) = open(rig())
            connection.send("POST /mcp HTTP/1.0\r\nHost: 127.0.0.1:47311\r\n\r\n")
            runCurrent()
            assertEquals(505, connection.answers().single().status)
        }

    @Test
    fun `a header value with a character no header may hold is a HeaderMismatch with a JSON-RPC error and no id`() =
        runTest {
            val nonAscii = String(byteArrayOf(0xC3.toByte(), 0xA9.toByte()), Charsets.UTF_8)
            val requests =
                listOf(
                    Http.list(extra = listOf("X-A" to "caf$nonAscii")),
                    Http.call("phone_tap").replace("Mcp-Name: phone_tap", "Mcp-Name: phone" + Char(1) + "_tap"),
                )
            for (request in requests) {
                val (connection, _) = open(rig())
                connection.send(request)
                runCurrent()
                val answer = connection.answers().single()
                assertEquals(400, answer.status)
                assertEquals("application/json", answer.headers["content-type"])
                assertEquals("close", answer.headers["connection"])
                val expected =
                    """{"jsonrpc":"2.0","error":{"code":-32020,""" +
                        """"message":"Header mismatch: a header value has a character no header may hold"}}"""
                assertEquals(expected, answer.body)
                assertTrue(connection.outputEnded, "then drained and closed, as every refusal")
            }
        }

    @Test
    fun `a body cut short goes unanswered, one that comes too slowly is refused`() =
        runTest {
            val (short, _) = open(rig())
            short.send(Http.list().dropLast(5))
            short.end()
            runCurrent()
            assertEquals("", short.written)
            assertTrue(short.closed)

            val (slow, _) = open(rig())
            slow.send(Http.list().dropLast(5))
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(408, slow.answers().single().status)
        }

    @Test
    fun `an answer that cannot be written ends the connection`() =
        runTest {
            val rig = rig()
            val (json, _) = open(rig)
            json.stuckFrom = 0
            json.send(Http.list())
            advanceTimeBy(10.seconds)
            runCurrent()
            assertTrue(json.closed)
            assertEquals("", json.written)

            val (refusal, _) = open(rig)
            refusal.stuckFrom = 0
            refusal.send(Http.post("{}", base = Http.BASE.drop(1)))
            advanceTimeBy(10.seconds)
            runCurrent()
            assertTrue(refusal.closed)
            assertFalse(refusal.outputEnded, "nothing written, nothing to end")
        }

    @Test
    fun `a stream cancelled, as when the server closes, gives its call up even when giving up has to wait`() =
        runTest {
            val rig = rig()
            val givenUp = CompletableDeferred<Unit>()
            rig.submit = {
                object : ClientCall {
                    override val waitingFor: WaitReason? = null

                    override suspend fun answer(): ClientAnswer = awaitCancellation()

                    override suspend fun cancel() {
                        delay(1) // As giving up waits for the tasks' lock.
                        givenUp.complete(Unit)
                    }
                }
            }
            val (connection, job) = open(rig)
            connection.send(Http.call("phone_tap", id = 3))
            runCurrent()
            job.cancel()
            runCurrent()
            advanceTimeBy(2)
            runCurrent()
            assertTrue(givenUp.isCompleted, "given up although its stream was cancelled")
            assertTrue(job.isCompleted)
        }

    @Test
    fun `a call that cannot be answered streams an internal error`() =
        runTest {
            val rig = rig()
            val failed = ClientAnswer.Failed(JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))
            rig.submit = {
                object : ClientCall {
                    override val waitingFor: WaitReason? = null

                    override suspend fun answer(): ClientAnswer = failed

                    override suspend fun cancel() = error("an answered call is not given up")
                }
            }
            val (connection, _) = open(rig)
            connection.send(Http.call("phone_tap", id = 3))
            runCurrent()
            assertEquals(
                listOf(
                    Json.parseToJsonElement(
                        """{"jsonrpc":"2.0","id":3,"error":{"code":-32603,"message":"Internal error"}}""",
                    ),
                ),
                connection.answers().single().events(),
            )
        }

    /** The call of `send` was given up while it waited: the card withdrawn, the call cancelled, not sent. */
    private fun legacyCall(
        tool: String,
        id: Int,
    ): String {
        val params = """{"name":"$tool","arguments":{"reason":"x"}}"""
        return Http.legacy("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":$params}""")
    }

    private fun legacyCancel(id: Int): String =
        Http.legacy("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$id}}""")

    private suspend fun assertGivenUp(rig: HttpRig) {
        val events = rig.client.events()
        assertTrue(events.any { it is PromptWithdrawn }, "the card is withdrawn")
        assertEquals(
            ToolStatus.CANCELLED,
            rig.client
                .resultRecord("mcp-1")
                .result.status,
        )
        assertTrue(send.calls.isEmpty(), "never sent")
        assertFalse(rig.client.tasks.paused.value)
    }
}
