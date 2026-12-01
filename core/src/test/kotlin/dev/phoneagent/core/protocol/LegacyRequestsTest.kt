package dev.phoneagent.core.protocol

import dev.phoneagent.core.protocol.McpExchanges.dispatcher
import dev.phoneagent.core.protocol.McpExchanges.error
import dev.phoneagent.core.protocol.McpExchanges.json
import dev.phoneagent.core.protocol.McpExchanges.legacy
import dev.phoneagent.core.protocol.McpExchanges.obj
import dev.phoneagent.core.protocol.McpExchanges.replied
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The `capabilities` and `clientInfo` an `initialize` must carry. */
private const val CLIENT = """"capabilities":{},"clientInfo":{"name":"c","version":"1"}"""

/** Requests in the handshake revisions 2025-11-25 and 2025-06-18, served without a session. */
class LegacyRequestsTest {
    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `initialize agrees on a served legacy version and mints no session`(version: String) {
        val params = """"protocolVersion":"$version","capabilities":{},"clientInfo":{"name":"c","version":"1"}"""
        val outcome = dispatcher.handle(McpPost(null, null, null, McpExchanges.body("initialize", params)))
        val expected =
            json(
                """
                {"jsonrpc":"2.0","id":1,"result":{
                  "protocolVersion":"$version",
                  "capabilities":{"tools":{}},
                  "serverInfo":{"name":"phoneagent","version":"1.2.3"},
                  "instructions":"（说明）"}}
                """.trimIndent(),
            )
        assertEquals(expected, replied(200, outcome))
    }

    @Test
    fun `initialize answers 2025-11-25 to a version it does not serve in that era`() {
        for (asked in listOf("2025-03-26", "2024-11-05", "2026-07-28", "1900-01-01")) {
            val params = """"protocolVersion":"$asked","capabilities":{},"clientInfo":{"name":"c","version":"1"}"""
            val result =
                replied(200, dispatcher.handle(McpPost(null, null, null, McpExchanges.body("initialize", params))))
            assertEquals(json("\"2025-11-25\""), result.obj("result")["protocolVersion"], asked)
        }
    }

    @Test
    fun `initialize needs a protocol version`() {
        for (params in listOf(null, "\"capabilities\":{}", "\"protocolVersion\":20251125")) {
            val (code, message) =
                error(
                    200,
                    dispatcher.handle(McpPost(null, null, null, McpExchanges.body("initialize", params))),
                )
            assertEquals(JsonRpcError.INVALID_PARAMS, code, params)
            assertEquals("Invalid params: params.protocolVersion must be a string", message)
        }
    }

    @Test
    fun `initialize needs capabilities and clientInfo, both objects`() {
        val capabilities = "\"capabilities\":{}"
        val clientInfo = "\"clientInfo\":{\"name\":\"c\",\"version\":\"1\"}"
        val wrong = listOf(null, "null", "42", "\"x\"", "[]")
        val cases =
            wrong.map { listOfNotNull(it?.let { v -> "\"capabilities\":$v" }, clientInfo) to "capabilities" } +
                wrong.map { listOfNotNull(capabilities, it?.let { v -> "\"clientInfo\":$v" }) to "clientInfo" }
        for ((fields, field) in cases) {
            val params = (listOf("\"protocolVersion\":\"2025-11-25\"") + fields).joinToString(",")
            val (code, message) =
                error(200, dispatcher.handle(McpPost(null, null, null, McpExchanges.body("initialize", params))))
            assertEquals(JsonRpcError.INVALID_PARAMS, code, params)
            assertEquals("Invalid params: params.$field must be an object", message, params)
        }
    }

    @Test
    fun `initialize is legacy under any header but a modern one`() {
        val params = """"protocolVersion":"2025-06-18",$CLIENT"""
        for (header in listOf("2025-06-18", "2025-11-25", "2099-01-01")) {
            val result =
                replied(200, dispatcher.handle(McpPost(header, null, null, McpExchanges.body("initialize", params))))
            assertEquals(json("\"2025-06-18\""), result.obj("result")["protocolVersion"], header)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `a request with the modern _meta under a legacy header is a header mismatch`(version: String) {
        val modern =
            """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",""" +
                """"io.modelcontextprotocol/clientCapabilities":{}}"""
        val requests =
            listOf(
                "tools/list" to modern,
                "tools/call" to "$modern,\"name\":\"phone_observe\"",
                "ping" to """"_meta":{"io.modelcontextprotocol/protocolVersion":"$version"}""",
            )
        for ((method, params) in requests) {
            val (code, message) = error(400, legacy(version, method, params))
            assertEquals(JsonRpcError.HEADER_MISMATCH, code, method)
            assertEquals("Header mismatch: MCP-Protocol-Version does not match _meta", message)
        }
        val legacyMeta =
            listOf(
                null,
                "\"cursor\":null",
                "\"_meta\":5",
                "\"_meta\":{\"progressToken\":1}",
                "\"_meta\":{\"io.modelcontextprotocol/related-task\":{\"taskId\":\"t\"}}",
            )
        for (params in legacyMeta) replied(200, legacy(version, "tools/list", params))
        val initialize = """"protocolVersion":"$version",$CLIENT,$modern"""
        val opening = McpPost(version, null, null, McpExchanges.body("initialize", initialize))
        val agreed = replied(200, dispatcher.handle(opening))
        assertEquals(json("\"$version\""), agreed.obj("result")["protocolVersion"], "initialize selects legacy")
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `ping answers an empty result`(version: String) {
        assertEquals(json("""{"jsonrpc":"2.0","id":1,"result":{}}"""), replied(200, legacy(version, "ping")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `the tool list has no fields of the later revision`(version: String) {
        val result = replied(200, legacy(version, "tools/list")).obj("result")
        assertEquals(listOf("tools"), result.keys.toList())
        assertEquals(McpExchanges.TOOLS.map { it.toJson() }, (result["tools"] as JsonArray).toList())
        val (code, _) = error(200, legacy(version, "tools/list", "\"cursor\":\"p2\""))
        assertEquals(JsonRpcError.INVALID_PARAMS, code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `a call needs no Mcp-Name and carries its token`(version: String) {
        val params = """"name":"phone_tap","arguments":{"x":1},"_meta":{"progressToken":"p"}"""
        val expected =
            McpOutcome.Call(
                JsonRpcId.Numeric(1),
                McpVersion.of(version)!!,
                "phone_tap",
                buildJsonObject { put("x", 1) },
                JsonRpcId.Text("p"),
                client = null,
            )
        assertEquals(expected, legacy(version, "tools/call", params))
        val bare = legacy(version, "tools/call", "\"name\":\"phone_observe\"") as McpOutcome.Call
        assertEquals(null, bare.progressToken)
        assertEquals(JsonObject(emptyMap()), bare.arguments)
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `a malformed or unknown call is invalid params`(version: String) {
        for (params in listOf(null, "\"name\":\"run_shell\"", "\"name\":\"phone_tap\",\"arguments\":\"x\"")) {
            val (code, _) = error(200, legacy(version, "tools/call", params))
            assertEquals(JsonRpcError.INVALID_PARAMS, code, params)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `methods it does not serve are not found, with status 200`(version: String) {
        for (method in listOf("server/discover", "resources/list", "logging/setLevel", "completion/complete")) {
            val (code, message) = error(200, legacy(version, method))
            assertEquals(JsonRpcError.METHOD_NOT_FOUND, code, method)
            assertEquals("Method not found", message)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["2025-11-25", "2025-06-18"])
    fun `a call's answer has no resultType and no server identity`(version: String) {
        val call = legacy(version, "tools/call", "\"name\":\"phone_tap\"") as McpOutcome.Call
        val result =
            CallToolResult(
                listOf(ContentBlock.Text("好")),
                isError = false,
                meta =
                    buildJsonObject {
                        put(CallToolResult.CALL, "c")
                    },
            )
        val expected =
            json(
                """
                {"jsonrpc":"2.0","id":1,"result":{
                  "content":[{"type":"text","text":"好"}],"isError":false,"_meta":{"dev.phoneagent/call":"c"}}}
                """.trimIndent(),
            )
        assertEquals(expected, json(dispatcher.callResult(call, result)))
    }
}
