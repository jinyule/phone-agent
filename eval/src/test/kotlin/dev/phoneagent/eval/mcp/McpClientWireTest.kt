package dev.phoneagent.eval.mcp

import dev.phoneagent.core.protocol.ContentBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/** What the client sends, and every answer the real server never gives, from a mock server. */
@Timeout(30)
@Suppress("InjectDispatcher") // Real sockets: the client blocks on real IO threads.
class McpClientWireTest {
    private val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private val client = McpClient(server.url("/mcp"), JvmPhone.TOKEN, JvmPhone.HTTP, Dispatchers.IO)

    @AfterEach
    fun stop() {
        server.close()
    }

    private fun next(): RecordedRequest = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "no request" }

    private fun RecordedRequest.json(): JsonObject = Json.parseToJsonElement(checkNotNull(body).utf8()).jsonObject

    private fun answer(
        type: String,
        body: String,
        code: Int = 200,
    ) = server.enqueue(
        MockResponse
            .Builder()
            .code(code)
            .addHeader("Content-Type", type)
            .body(body)
            .build(),
    )

    private fun json(
        body: String,
        code: Int = 200,
    ) = answer("application/json", body, code)

    private fun stream(body: String) = answer("text/event-stream", body)

    private fun result(
        id: Int,
        result: String,
    ): String = """{"jsonrpc":"2.0","id":$id,"result":$result}"""

    private val tools = """{"resultType":"complete","tools":[{"name":"phone_observe"}]}"""
    private val observed = """{"resultType":"complete","content":[{"type":"text","text":"屏幕"}],"isError":false}"""
    private val arguments = buildJsonObject { put("reason", "看") }

    private fun call(name: String = "phone_observe") = runBlocking { client.call(name, arguments) }

    private fun failure(block: suspend () -> Unit): McpException =
        assertThrows<McpException> { runBlocking { block() } }

    @Test
    fun `a request carries the revision's meta and headers, the token as bearer`() {
        stream("event: message\ndata: ${result(1, observed)}\n\n")
        call()
        val sent = next()
        assertEquals("POST", sent.method)
        assertEquals("2026-07-28", sent.headers["MCP-Protocol-Version"])
        assertEquals("tools/call", sent.headers["Mcp-Method"])
        assertEquals("phone_observe", sent.headers["Mcp-Name"])
        assertEquals("application/json, text/event-stream", sent.headers["Accept"])
        assertTrue(sent.headers["Authorization"] == "Bearer ${JvmPhone.TOKEN.reveal()}", "the token is sent as bearer")
        val body = sent.json()
        assertEquals("2.0", body.getValue("jsonrpc").jsonPrimitive.content)
        assertEquals("tools/call", body.getValue("method").jsonPrimitive.content)
        val params = body.getValue("params").jsonObject
        val meta = params.getValue("_meta").jsonObject
        assertEquals("2026-07-28", meta.getValue("io.modelcontextprotocol/protocolVersion").jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), meta.getValue("io.modelcontextprotocol/clientCapabilities"))
        assertEquals(EVAL_CLIENT.toJson(), meta.getValue("io.modelcontextprotocol/clientInfo"))
        assertEquals("phone_observe", params.getValue("name").jsonPrimitive.content)
        assertEquals(arguments, params.getValue("arguments"))
    }

    @Test
    fun `each request has its own id, and only a call names its tool`() {
        json(result(1, tools))
        json(result(2, tools))
        runBlocking {
            client.tools()
            client.tools()
        }
        val first = next()
        val second = next()
        assertEquals(
            "1",
            first
                .json()
                .getValue("id")
                .jsonPrimitive.content,
        )
        assertEquals(
            "2",
            second
                .json()
                .getValue("id")
                .jsonPrimitive.content,
        )
        assertEquals("tools/list", first.headers["Mcp-Method"])
        assertNull(first.headers["Mcp-Name"])
    }

    @Test
    fun `a name that is not plain header text travels encoded`() {
        stream("data: ${result(1, observed)}\n\n")
        call("看屏幕")
        assertEquals("=?base64?55yL5bGP5bmV?=", next().headers["Mcp-Name"])
    }

    @Test
    fun `header values are plain when they can be, else base64 between the markers`() {
        assertEquals("phone_tap", headerValue("phone_tap"))
        assertEquals("a b\tc~", headerValue("a b\tc~"))
        assertEquals("=?base64?w6k=?=", headerValue("é"))
        assertEquals("=?base64?bGluZQpicmVhaw==?=", headerValue("line\nbreak"))
        assertEquals("=?base64?PT9iYXNlNjQ/eD89?=", headerValue("=?base64?x?="))
        assertEquals("=?base64?x", headerValue("=?base64?x"))
        assertEquals("x?=", headerValue("x?="))
    }

    @Test
    fun `in a stream, comments and notifications before the answer are skipped`() {
        val progress = """{"jsonrpc":"2.0","method":"notifications/progress","params":{"progress":1}}"""
        stream(":\n\nevent: message\ndata: $progress\n\n:\n\nevent: message\ndata: ${result(1, observed)}\n\n")
        val result = call()
        assertEquals(listOf(ContentBlock.Text("屏幕")), result.content)
        assertFalse(result.isError)
    }

    @Test
    fun `the answer as the stream's last event, ended by its blank line, is read`() {
        stream("data: ${result(1, observed)}\n\n")
        assertEquals(listOf(ContentBlock.Text("屏幕")), call().content)
    }

    @Test
    fun `an answer in another event type is not the answer`() {
        stream("event: other\ndata: ${result(1, observed)}\n\n")
        assertTrue("without the answer" in "${failure { client.call("phone_observe", arguments) }.message}")
    }

    @Test
    fun `a stream that ends before the answer, or inside it, fails`() {
        stream(":\n\n")
        assertTrue("without the answer" in "${failure { client.call("phone_observe", arguments) }.message}")
        stream("data: ${result(2, observed)}\n")
        assertTrue("without the answer" in "${failure { client.call("phone_observe", arguments) }.message}")
    }

    @Test
    fun `an answer to another request fails, in a stream or as JSON`() {
        stream("data: ${result(7, observed)}\n\n")
        assertTrue("id" in "${failure { client.call("phone_observe", arguments) }.message}")
        json(result(9, tools))
        assertTrue("id" in "${failure { client.tools() }.message}")
    }

    @Test
    fun `a JSON answer is read whole`() {
        json(result(1, observed))
        assertEquals(listOf(ContentBlock.Text("屏幕")), call().content)
    }

    @Test
    fun `isError and _meta are taken as sent`() {
        val failed =
            """{"resultType":"complete","content":[],"isError":true,"_meta":{"dev.phoneagent/status":"ERROR"}}"""
        json(result(1, failed))
        val result = call()
        assertTrue(result.isError)
        assertEquals(
            "ERROR",
            result.meta
                .getValue("dev.phoneagent/status")
                .jsonPrimitive.content,
        )
        json(result(2, """{"resultType":"complete","content":[]}"""))
        val bare = call()
        assertFalse(bare.isError)
        assertEquals(JsonObject(emptyMap()), bare.meta)
    }

    @Test
    fun `images keep their data and type`() {
        val image = """{"type":"image","data":"AAEC","mimeType":"image/png"}"""
        json(result(1, """{"resultType":"complete","content":[$image]}"""))
        assertEquals(listOf(ContentBlock.Image("AAEC", "image/png")), call().content)
    }

    @Test
    fun `a result of the wrong shape fails`() {
        val shapes =
            listOf(
                """{"content":[]}""",
                """{"resultType":"incomplete","content":[]}""",
                """{"resultType":"complete"}""",
                """{"resultType":"complete","content":[],"isError":"true"}""",
                """{"resultType":"complete","content":[],"isError":1}""",
                """{"resultType":"complete","content":[],"_meta":[]}""",
                """{"resultType":"complete","content":[1]}""",
                """{"resultType":"complete","content":[{"type":"audio"}]}""",
                """{"resultType":"complete","content":[{"type":"text"}]}""",
                """{"resultType":"complete","content":[{"type":"image","mimeType":"image/png"}]}""",
                """{"resultType":"complete","content":[{"type":"image","data":"AAEC"}]}""",
            )
        val failures =
            shapes.mapIndexed { n, shape ->
                json(result(n + 1, shape))
                runCatching { call() }.exceptionOrNull()
            }
        assertEquals(shapes.map { true }, failures.map { it is McpException && "malformed" in "${it.message}" })
    }

    @Test
    fun `an answer that is not a JSON-RPC message fails`() {
        val bodies = listOf("not json", "[1]", """{"id":1,"result":{}}""", """{"jsonrpc":"1.0","id":1,"result":{}}""")
        val failures =
            bodies.map { body ->
                json(body)
                runCatching { runBlocking { client.tools() } }.exceptionOrNull()
            }
        assertEquals(bodies.map { true }, failures.map { it is McpException && "malformed" in "${it.message}" })
    }

    @Test
    fun `an answer of another type fails`() {
        answer("text/plain", "ok")
        assertTrue("text/plain" in "${failure { client.tools() }.message}")
    }

    @Test
    fun `an error answer is refused with its code and message, whatever the status`() {
        json("""{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"Invalid params: Unknown tool"}}""")
        val invalid = assertThrows<McpRefused> { call() }
        assertEquals(200, invalid.status)
        assertEquals(-32602, invalid.code)
        assertTrue("Unknown tool" in "${invalid.message}")
        json("""{"jsonrpc":"2.0","id":2,"error":{"code":-32020,"message":"Header mismatch: x"}}""", code = 400)
        val mismatch = assertThrows<McpRefused> { call() }
        assertEquals(400, mismatch.status)
        assertEquals(-32020, mismatch.code)
    }

    @Test
    fun `a refusal without an error object keeps its status only`() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(401)
                .addHeader("WWW-Authenticate", "Bearer")
                .build(),
        )
        val unauthorized = assertThrows<McpRefused> { call() }
        assertEquals(401, unauthorized.status)
        assertNull(unauthorized.code)
        json("not json", code = 503)
        assertNull(assertThrows<McpRefused> { call() }.code)
        json("""{"jsonrpc":"2.0","error":{"message":"x"}}""", code = 400)
        assertNull(assertThrows<McpRefused> { call() }.code)
    }

    @Test
    fun `discover reads the versions and the instructions, and needs the version spoken`() {
        json(result(1, """{"resultType":"complete","supportedVersions":["2026-07-28"],"instructions":"说明"}"""))
        assertEquals(Discovery(listOf("2026-07-28"), "说明"), runBlocking { client.discover() })
        assertEquals("server/discover", next().headers["Mcp-Method"])
        json(result(2, """{"resultType":"complete","supportedVersions":["2025-11-25"],"instructions":"说明"}"""))
        assertTrue("does not speak" in "${failure { client.discover() }.message}")
        json(result(3, """{"resultType":"complete","instructions":"说明"}"""))
        assertTrue("malformed" in "${failure { client.discover() }.message}")
        json(result(4, """{"resultType":"complete","supportedVersions":[1],"instructions":"说明"}"""))
        assertTrue("malformed" in "${failure { client.discover() }.message}")
        json(result(5, """{"resultType":"complete","supportedVersions":["2026-07-28"]}"""))
        assertTrue("malformed" in "${failure { client.discover() }.message}")
    }

    @Test
    fun `a tool list of another shape, or paged, fails`() {
        json(result(1, """{"resultType":"complete","tools":{}}"""))
        assertTrue("malformed" in "${failure { client.tools() }.message}")
        json(result(2, """{"resultType":"complete","tools":[1]}"""))
        assertTrue("malformed" in "${failure { client.tools() }.message}")
        json(result(3, """{"resultType":"complete","tools":[],"nextCursor":"2"}"""))
        assertTrue("one page" in "${failure { client.tools() }.message}")
        json(result(4, """{"resultType":"complete","tools":[],"nextCursor":null}"""))
        assertEquals(emptyList<JsonObject>(), runBlocking { client.tools() })
    }

    @Test
    fun `a connection that fails is an IOException naming no token`() {
        server.close()
        val failed = assertThrows<java.io.IOException> { call() }
        assertFalse(JvmPhone.TOKEN.reveal() in "$failed")
    }
}
