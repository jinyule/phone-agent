package dev.phoneagent.core.protocol

import dev.phoneagent.core.protocol.McpExchanges.MODERN
import dev.phoneagent.core.protocol.McpExchanges.body
import dev.phoneagent.core.protocol.McpExchanges.dispatcher
import dev.phoneagent.core.protocol.McpExchanges.error
import dev.phoneagent.core.protocol.McpExchanges.json
import dev.phoneagent.core.protocol.McpExchanges.meta
import dev.phoneagent.core.protocol.McpExchanges.modern
import dev.phoneagent.core.protocol.McpExchanges.obj
import dev.phoneagent.core.protocol.McpExchanges.replied
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Base64

/** Requests in the stateless revision 2026-07-28. */
class ModernRequestsTest {
    private companion object {
        const val NEEDED = "io.modelcontextprotocol/protocolVersion and io.modelcontextprotocol/clientCapabilities"
    }

    @Test
    fun `discover names the served versions, the tools capability and the instructions`() {
        val answer = replied(200, modern("server/discover"))
        val expected =
            json(
                """
                {"jsonrpc":"2.0","id":1,"result":{
                  "resultType":"complete",
                  "supportedVersions":["2026-07-28","2025-11-25","2025-06-18"],
                  "capabilities":{"tools":{}},
                  "instructions":"（说明）",
                  "ttlMs":86400000,
                  "cacheScope":"private",
                  "_meta":{"io.modelcontextprotocol/serverInfo":{"name":"phoneagent","version":"1.2.3"}}}}
                """.trimIndent(),
            )
        assertEquals(expected, answer)
    }

    @Test
    fun `the tool list is one page with caching hints`() {
        val result = replied(200, modern("tools/list")).obj("result")
        assertEquals(
            listOf("resultType", "tools", "ttlMs", "cacheScope", "_meta"),
            result.keys.toList(),
        )
        assertEquals(
            McpExchanges.TOOLS.map { it.toJson() },
            (result["tools"] as kotlinx.serialization.json.JsonArray).toList(),
        )
        assertEquals(json("\"complete\""), result["resultType"])
    }

    @Test
    fun `a cursor is refused, a null cursor is no cursor`() {
        val (code, message) = error(200, modern("tools/list", params = "${meta()},\"cursor\":\"p2\""))
        assertEquals(JsonRpcError.INVALID_PARAMS, code)
        assertEquals("Invalid params: this server does not paginate", message)
        replied(200, modern("tools/list", params = "${meta()},\"cursor\":null")).obj("result")
    }

    @Test
    fun `a call of a listed tool goes to the transport with its arguments, token and client`() {
        val params = "${meta(
            extra = ",\"progressToken\":\"pt-1\"",
        )},\"name\":\"phone_tap\",\"arguments\":{\"ref\":\"e5\"}"
        val outcome = modern("tools/call", params = params, name = "phone_tap")
        val expected =
            McpOutcome.Call(
                JsonRpcId.Numeric(1),
                McpVersion.V2026_07_28,
                "phone_tap",
                buildJsonObject { put("ref", "e5") },
                JsonRpcId.Text("pt-1"),
                Implementation("pc-client", "0.9"),
            )
        assertEquals(expected, outcome)
    }

    @Test
    fun `a call without arguments has empty arguments, and an integer token is a token`() {
        val params = "${meta(extra = ",\"progressToken\":42")},\"name\":\"phone_observe\""
        val call = modern("tools/call", params = params, name = "phone_observe") as McpOutcome.Call
        assertEquals(JsonObject(emptyMap()), call.arguments)
        assertEquals(JsonRpcId.Numeric(42), call.progressToken)
    }

    @Test
    fun `a token of the right type past the id limits gets no progress, and the call still runs`() {
        val longest = "t".repeat(JsonRpcId.MAX_LENGTH)
        val kept =
            mapOf(
                "\"$longest\"" to JsonRpcId.Text(longest),
                "-9223372036854775808" to JsonRpcId.Numeric(Long.MIN_VALUE),
                "9223372036854775807" to JsonRpcId.Numeric(Long.MAX_VALUE),
            )
        val past = listOf("\"${longest}t\"", "9223372036854775808", "-9223372036854775809")
        for ((token, expected) in kept + past.associateWith { null }) {
            val params = "${meta(extra = ",\"progressToken\":$token")},\"name\":\"phone_observe\""
            val call = modern("tools/call", params = params, name = "phone_observe") as McpOutcome.Call
            assertEquals("phone_observe", call.tool, token)
            assertEquals(expected, call.progressToken, token)
        }
    }

    @Test
    fun `a call without a token or client info has neither`() {
        val params =
            """"_meta":{"io.modelcontextprotocol/protocolVersion":"$MODERN",""" +
                """"io.modelcontextprotocol/clientCapabilities":{}},"name":"phone_observe""""
        val call = modern("tools/call", params = params, name = "phone_observe") as McpOutcome.Call
        assertEquals(null, call.progressToken)
        assertEquals(null, call.client)
    }

    @Test
    fun `Mcp-Name must be present and equal params name after decoding`() {
        val params = "${meta()},\"name\":\"phone_tap\""
        val encoded = "=?base64?" + Base64.getEncoder().encodeToString("phone_tap".toByteArray()) + "?="
        assertEquals("phone_tap", (modern("tools/call", params = params, name = encoded) as McpOutcome.Call).tool)
        for (header in listOf(null, "phone_observe", "PHONE_TAP", "=?base64?!!?=")) {
            val (code, message) = error(400, modern("tools/call", params = params, name = header))
            assertEquals(JsonRpcError.HEADER_MISMATCH, code, "$header")
            assertEquals("Header mismatch: Mcp-Name is missing or does not match params.name", message)
        }
    }

    @Test
    fun `a plain Mcp-Name with a character no header may hold matches nothing, not even an equal params name`() {
        // Over HTTP the head refuses such a value first, with the same code (HttpHead INVALID_VALUE).
        val name = "phone_tap" + Char(0xE9)
        val (code, message) = error(400, modern("tools/call", params = "${meta()},\"name\":\"$name\"", name = name))
        assertEquals(JsonRpcError.HEADER_MISMATCH, code, "not the unknown tool it would be if it matched")
        assertEquals("Header mismatch: Mcp-Name is missing or does not match params.name", message)
    }

    @Test
    fun `a malformed call is invalid params`() {
        val cases =
            mapOf(
                "${meta()}" to "params.name must be a string",
                "${meta()},\"name\":7" to "params.name must be a string",
                "${meta()},\"name\":\"phone_tap\",\"arguments\":[1]" to "params.arguments must be an object",
                "${meta()},\"name\":\"phone_tap\",\"arguments\":null" to "params.arguments must be an object",
                "${meta(extra = ",\"progressToken\":true")},\"name\":\"phone_tap\"" to
                    "progressToken must be a string or an integer",
                "${meta(extra = ",\"progressToken\":1.5")},\"name\":\"phone_tap\"" to
                    "progressToken must be a string or an integer",
            ) +
                listOf("null", "{}", "[1]", "1e2", "-1.0").associate {
                    "${meta(extra = ",\"progressToken\":$it")},\"name\":\"phone_tap\"" to
                        "progressToken must be a string or an integer"
                }
        for ((params, reason) in cases) {
            val (code, message) = error(200, modern("tools/call", params = params, name = "phone_tap"))
            assertEquals(JsonRpcError.INVALID_PARAMS, code, params)
            assertEquals("Invalid params: $reason", message, params)
        }
    }

    @Test
    fun `an unknown tool is invalid params with a fixed message`() {
        val params = "${meta()},\"name\":\"run_shell\""
        val (code, message) = error(200, modern("tools/call", params = params, name = "run_shell"))
        assertEquals(JsonRpcError.INVALID_PARAMS, code)
        assertEquals("Invalid params: Unknown tool", message)
    }

    @Test
    fun `methods this revision does not have are 404`() {
        for (method in listOf(
            "ping",
            "initialize",
            "resources/list",
            "prompts/get",
            "logging/setLevel",
            "subscriptions/listen",
        )) {
            val (code, message) = error(404, modern(method))
            assertEquals(JsonRpcError.METHOD_NOT_FOUND, code, method)
            assertEquals("Method not found", message)
        }
    }

    @Test
    fun `a request without the required _meta is 400 invalid params`() {
        val version = "\"io.modelcontextprotocol/protocolVersion\""
        val capabilities = "\"io.modelcontextprotocol/clientCapabilities\""
        val bodies =
            listOf(
                body("tools/list", null),
                body("tools/list", "\"cursor\":null"),
                body("tools/list", "\"_meta\":1"),
                body("tools/list", "\"_meta\":{$capabilities:{}}"),
                body("tools/list", "\"_meta\":{$version:20260728,$capabilities:{}}"),
                body("tools/list", "\"_meta\":{$version:{},$capabilities:{}}"),
                body("tools/list", "\"_meta\":{$version:\"$MODERN\"}"),
                body("tools/list", "\"_meta\":{$version:\"$MODERN\",$capabilities:[]}"),
            )
        for (request in bodies) {
            val (code, message) = error(400, dispatcher.handle(McpPost(MODERN, "tools/list", null, request)))
            assertEquals(JsonRpcError.INVALID_PARAMS, code, request)
            assertEquals("Invalid params: _meta needs $NEEDED", message)
        }
    }

    @Test
    fun `the version in _meta must equal the header`() {
        val (code, message) = error(400, modern("tools/list", params = meta("2025-11-25")))
        assertEquals(JsonRpcError.HEADER_MISMATCH, code)
        assertEquals("Header mismatch: MCP-Protocol-Version does not match _meta", message)
    }

    @Test
    fun `Mcp-Method must be present and equal the method`() {
        for (header in listOf(null, "tools/call", "Tools/List")) {
            val (code, message) = error(400, modern("tools/list", methodHeader = header))
            assertEquals(JsonRpcError.HEADER_MISMATCH, code, "$header")
            assertEquals("Header mismatch: Mcp-Method is missing or does not match the method", message)
        }
    }

    @Test
    fun `an unsupported version is 400 with the served versions and the one asked for`() {
        for (version in listOf("2099-01-01", "2025-03-26", "2024-11-05", "")) {
            val answer = replied(400, modern("tools/list", params = meta(version), version = version))
            val expected =
                json(
                    """
                    {"code":-32022,"message":"Unsupported protocol version",
                     "data":{"supported":["2026-07-28","2025-11-25","2025-06-18"],"requested":"$version"}}
                    """.trimIndent(),
                )
            assertEquals(expected, answer["error"], version)
        }
    }

    @Test
    fun `a request without a version header is a header mismatch naming the served versions`() {
        val (code, message) = error(400, modern("tools/list", version = null))
        assertEquals(JsonRpcError.HEADER_MISMATCH, code)
        assertEquals(
            "Header mismatch: MCP-Protocol-Version is missing; served: 2026-07-28, 2025-11-25, 2025-06-18",
            message,
        )
    }

    @Test
    fun `a call's answer carries resultType and the server identity beside its own _meta`() {
        val call =
            modern(
                "tools/call",
                params = "${meta()},\"name\":\"phone_tap\"",
                name = "phone_tap",
            ) as McpOutcome.Call
        val result =
            CallToolResult(
                listOf(ContentBlock.Text("好")),
                isError = true,
                meta =
                    buildJsonObject {
                        put(CallToolResult.TASK, "t1")
                    },
            )
        val expected =
            json(
                """
                {"jsonrpc":"2.0","id":1,"result":{
                  "resultType":"complete",
                  "content":[{"type":"text","text":"好"}],
                  "isError":true,
                  "_meta":{"dev.phoneagent/task":"t1","io.modelcontextprotocol/serverInfo":{"name":"phoneagent","version":"1.2.3"}}}}
                """.trimIndent(),
            )
        assertEquals(expected, json(dispatcher.callResult(call, result)))
        assertEquals(
            json("""{"jsonrpc":"2.0","id":1,"error":{"code":-32603,"message":"Internal error"}}"""),
            json(dispatcher.callError(call, JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))),
        )
    }

    @Test
    fun `the id comes back as it was sent`() {
        val outcome = dispatcher.handle(McpPost(MODERN, "tools/list", null, body("tools/list", meta(), id = "\"abc\"")))
        assertEquals(json("\"abc\""), replied(200, outcome)["id"])
    }
}
