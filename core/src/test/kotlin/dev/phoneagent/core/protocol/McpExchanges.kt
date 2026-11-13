package dev.phoneagent.core.protocol

import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals

/** A small dispatcher and request builders for the protocol tests. */
internal object McpExchanges {
    const val MODERN = "2026-07-28"
    val SERVER = Implementation("phoneagent", "1.2.3")
    const val INSTRUCTIONS = "（说明）"

    val TOOLS =
        listOf(
            McpTool.of(FakeTool("phone_observe")),
            McpTool.of(FakeTool("phone_tap", risk = RiskClass.WRITE)),
        )

    val dispatcher = McpDispatcher(TOOLS, INSTRUCTIONS, SERVER)

    /** The `_meta` of a modern request declaring [version]. */
    fun meta(
        version: String = MODERN,
        extra: String = "",
    ): String =
        """"_meta":{"io.modelcontextprotocol/protocolVersion":"$version",""" +
            """"io.modelcontextprotocol/clientCapabilities":{},""" +
            """"io.modelcontextprotocol/clientInfo":{"name":"pc-client","version":"0.9"}$extra}"""

    /** A request body; [params] is the inside of the params object, or `null` for none. */
    fun body(
        method: String,
        params: String?,
        id: String = "1",
    ): String {
        val withParams = if (params == null) "" else ""","params":{$params}"""
        return """{"jsonrpc":"2.0","id":$id,"method":"$method"$withParams}"""
    }

    /** A modern request to [method] with the headers it needs, unless overridden. */
    fun modern(
        method: String,
        params: String = meta(),
        version: String? = MODERN,
        methodHeader: String? = method,
        name: String? = null,
    ): McpOutcome = dispatcher.handle(McpPost(version, methodHeader, name, body(method, params)))

    /** A legacy request to [method] in [version]. */
    fun legacy(
        version: String,
        method: String,
        params: String? = null,
    ): McpOutcome = dispatcher.handle(McpPost(version, null, null, body(method, params)))

    /** The JSON of a reply with [status]. */
    fun replied(
        status: Int,
        outcome: McpOutcome,
    ): JsonObject {
        val reply = outcome as? McpOutcome.Reply ?: error("expected a reply, got $outcome")
        assertEquals(status, reply.status, reply.body)
        return Json.parseToJsonElement(reply.body) as JsonObject
    }

    /** The error code and message of a reply with [status]. */
    fun error(
        status: Int,
        outcome: McpOutcome,
    ): Pair<Int, String> {
        val error = replied(status, outcome)["error"] as JsonObject
        return error.int("code") to error.text("message")
    }

    fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    fun JsonObject.text(key: String): String = (this[key] as kotlinx.serialization.json.JsonPrimitive).content

    fun JsonObject.int(key: String): Int = text(key).toInt()

    fun JsonObject.obj(key: String): JsonObject = this[key] as JsonObject
}
