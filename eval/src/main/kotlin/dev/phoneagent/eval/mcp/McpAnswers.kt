package dev.phoneagent.eval.mcp

import dev.phoneagent.core.protocol.CallToolResult
import dev.phoneagent.core.protocol.ContentBlock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.Response

/**
 * The server's answers, read at the boundary: every shape is checked here, and
 * anything else is an [McpException] (an error answer or an HTTP refusal is an [McpRefused]).
 */
internal object McpAnswers {
    /**
     * The message in [response] answering request [id]: its body when it is JSON, else the first
     * response of its event stream (notifications and other event types skipped).
     */
    fun answering(
        response: Response,
        id: Long,
    ): JsonObject {
        val type = response.body.contentType()?.let { "${it.type}/${it.subtype}" }
        if (response.code != HTTP_OK) throw refusal(response, type)
        val message =
            when (type) {
                JSON_TYPE -> {
                    message(response.body.string())
                }

                STREAM_TYPE -> {
                    streamed(EventStream(response.body.source()))
                        ?: fail("the stream ended without the answer")
                }

                else -> {
                    fail("unexpected answer type $type")
                }
            }
        if (message["id"] != JsonPrimitive(id)) malformed("id")
        return message
    }

    /** The `result` of [message], `complete`; an error answer is an [McpRefused]. */
    fun result(message: JsonObject): JsonObject {
        val error = message["error"] as? JsonObject
        if (error != null) throw McpRefused(HTTP_OK, code(error), error["message"].string() ?: "no message")
        val result = message["result"] as? JsonObject ?: malformed("result")
        if (result["resultType"].string() != COMPLETE) malformed("resultType")
        return result
    }

    /** A `server/discover` [result]; fails unless it lists [MCP_VERSION]. */
    fun discovery(result: JsonObject): Discovery {
        val versions = result["supportedVersions"] as? JsonArray ?: malformed("supportedVersions")
        val wires = versions.map { it.string() ?: malformed("supportedVersions") }
        val instructions = result["instructions"].string() ?: malformed("instructions")
        if (MCP_VERSION.wire !in wires) fail("the server does not speak ${MCP_VERSION.wire}: $wires")
        return Discovery(wires, instructions)
    }

    /** A `tools/list` [result]: its tools, which must be on one page. */
    fun tools(result: JsonObject): List<JsonObject> {
        val tools = result["tools"] as? JsonArray ?: malformed("tools")
        if (result["nextCursor"].string() != null) fail("the server pages its tools; one page is read")
        return tools.map { it as? JsonObject ?: malformed("tools") }
    }

    /** A `tools/call` [result]; `isError` absent is `false`, `_meta` absent is empty. */
    fun called(result: JsonObject): CallToolResult {
        val content = result["content"] as? JsonArray ?: malformed("content")
        val isError = (result["isError"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull
        if (result["isError"] != null && isError == null) malformed("isError")
        val meta = result["_meta"]?.let { it as? JsonObject ?: malformed("_meta") }
        return CallToolResult(content.map(::block), isError == true, meta ?: JsonObject(emptyMap()))
    }

    private fun streamed(events: EventStream): JsonObject? =
        generateSequence { events.next() }
            .filter { it.type == MESSAGE_EVENT }
            .map { message(it.data) }
            .firstOrNull { it["id"] != null && it["method"] == null }

    private fun refusal(
        response: Response,
        type: String?,
    ): McpRefused {
        val body = if (type == JSON_TYPE) parsed(response.body.string()) else null
        val error = body?.get("error") as? JsonObject
        return McpRefused(response.code, error?.let(::code), error?.get("message").string() ?: "no JSON-RPC error")
    }

    private fun message(text: String): JsonObject {
        val message = parsed(text) ?: malformed("JSON-RPC message")
        if (message["jsonrpc"].string() != "2.0") malformed("jsonrpc")
        return message
    }
}

private fun code(error: JsonObject): Int? = (error["code"] as? JsonPrimitive)?.content?.toIntOrNull()

private fun parsed(text: String): JsonObject? =
    try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (
        @Suppress("SwallowedException") notJson: SerializationException, // The caller reports it as malformed.
    ) {
        null
    }

private fun block(element: JsonElement): ContentBlock {
    val block = element as? JsonObject ?: malformed("content")
    return when (block["type"].string()) {
        "text" -> ContentBlock.Text(block["text"].string() ?: malformed("text"))
        "image" -> image(block)
        else -> malformed("content type")
    }
}

private fun image(block: JsonObject): ContentBlock.Image {
    val data = block["data"].string() ?: malformed("data")
    return ContentBlock.Image(data, block["mimeType"].string() ?: malformed("mimeType"))
}

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun fail(what: String): Nothing = throw McpException(what)

private fun malformed(what: String): Nothing = fail("the answer's $what is malformed")

private const val HTTP_OK = 200
private const val COMPLETE = "complete"
private const val JSON_TYPE = "application/json"
private const val STREAM_TYPE = "text/event-stream"
private const val MESSAGE_EVENT = "message"
