package dev.phoneagent.eval.mcp

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import dev.phoneagent.core.protocol.JsonRpcError
import dev.phoneagent.core.protocol.McpTool
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.PromptWithdrawn
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.seconds

/** The client against core's real ToolServer in this JVM, in real time. */
@Timeout(60)
@Suppress("InjectDispatcher") // Real sockets: the client blocks on real IO threads.
class McpClientTest {
    private val phones = mutableListOf<JvmPhone>()

    @AfterEach
    fun stop() {
        phones.forEach(JvmPhone::close)
    }

    private fun phone(unattended: Boolean = false): JvmPhone = JvmPhone(unattended = unattended).also { phones += it }

    private fun reason(text: String): JsonObject = buildJsonObject { put("reason", text) }

    private fun tap(ref: String): JsonObject =
        buildJsonObject {
            put("screen", "s12")
            put("ref", ref)
            put("reason", "点 $ref")
        }

    private fun CallToolResult.text(): String =
        content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }

    private suspend fun eventually(
        what: String,
        check: () -> Boolean,
    ) {
        withTimeoutOrNull(10.seconds) { while (!check()) delay(20) }
        assertTrue(check(), what)
    }

    @Test
    fun `discover names the version and the server's instructions`() =
        runBlocking {
            val discovery = phone().client().discover()
            assertTrue(MCP_VERSION in discovery.versions, "${discovery.versions}")
            assertEquals(JvmPhone.INSTRUCTIONS, discovery.instructions)
        }

    @Test
    fun `the tool list is the phone's tools as McpTool writes them, in order`() =
        runBlocking {
            val phone = phone()
            assertEquals(phone.tools.map { McpTool.of(it).toJson() }, phone.client().tools())
        }

    @Test
    fun `a call answers what the phone's loop recorded, with its status, task and call`() =
        runBlocking {
            val phone = phone()
            val observed = phone.client().call("phone_observe", reason("看一下"))
            assertFalse(observed.isError, observed.text())
            assertTrue("s12" in observed.text(), observed.text())
            assertEquals(ToolStatus.OK.name, observed.meta[CallToolResult.STATUS]?.jsonPrimitive?.content)
            assertEquals("pc-1", observed.meta[CallToolResult.TASK]?.jsonPrimitive?.content)
            val recorded = phone.events().filterIsInstance<ToolResultRecorded>().single()
            assertEquals(recorded.callId.value, observed.meta[CallToolResult.CALL]?.jsonPrimitive?.content)
        }

    @Test
    fun `a refused call comes back as an error result, not an exception`() =
        runBlocking {
            val phone = phone(unattended = true)
            val client = phone.client()
            client.call("phone_observe", reason("看一下"))
            val refused = client.call("phone_tap", tap("e10"))
            assertTrue(refused.isError, refused.text())
            assertEquals(ToolStatus.REFUSED.name, refused.meta[CallToolResult.STATUS]?.jsonPrimitive?.content)
        }

    @Test
    fun `a call that waits for the user on the phone returns once approved`() =
        runBlocking {
            val phone = phone()
            val client = phone.client()
            client.call("phone_observe", reason("看一下"))
            val sending = async(Dispatchers.Default) { client.call("phone_tap", tap("e10")) }
            eventually("the card is shown") { phone.events().any { it is ApprovalAsked } }
            val asked = phone.events().filterIsInstance<ApprovalAsked>().single()
            assertTrue(
                phone.tasks.latest.value!!
                    .answer(asked.promptId, UserReply.Approve),
            )
            val sent = withTimeout(10.seconds) { sending.await() }
            assertFalse(sent.isError, sent.text())
            assertEquals(1, phone.screen.actions.size)
        }

    @Test
    fun `giving a call up closes its stream, and the phone gives it up too`() =
        runBlocking {
            val phone = phone()
            val client = phone.client()
            client.call("phone_observe", reason("看一下"))
            val sending = async(Dispatchers.Default) { client.call("phone_tap", tap("e10")) }
            eventually("the card is shown") { phone.events().any { it is ApprovalAsked } }
            sending.cancel()
            assertNotNull(withTimeoutOrNull(5.seconds) { sending.join() }, "the caller is not let go")
            eventually("the card is withdrawn") { phone.events().any { it is PromptWithdrawn } }
            eventually("the call is cancelled") {
                phone.events().filterIsInstance<ToolResultRecorded>().any { it.result.status == ToolStatus.CANCELLED }
            }
            assertTrue(phone.screen.actions.isEmpty(), "nothing was tapped")
        }

    @Test
    fun `an unknown tool is refused with invalid params`() =
        runBlocking {
            val refused = assertThrows<McpRefused> { runBlocking { phone().client().call("phone_fly", reason("飞")) } }
            assertEquals(200, refused.status)
            assertEquals(JsonRpcError.INVALID_PARAMS, refused.code)
        }

    @Test
    fun `a wrong token is refused before anything else`() {
        val phone = phone()
        val wrong = Secret("wrongtoken" + "B".repeat(33))
        val refused = assertThrows<McpRefused> { runBlocking { phone.client(wrong).tools() } }
        assertEquals(401, refused.status)
        assertEquals(null, refused.code)
        assertFalse(wrong.reveal() in "${refused.message}")
    }

    private companion object {
        const val MCP_VERSION = "2026-07-28"
    }
}
