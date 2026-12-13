package dev.phoneagent.app.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream

/**
 * The result of the JSON-RPC request [body] sent with [bearer] to the server on 127.0.0.1:[port],
 * read until the server closes the connection.
 */
internal fun mcpResult(
    port: Int,
    bearer: String,
    body: String,
): JsonObject {
    val written =
        connect(port).use { socket ->
            socket.getOutputStream().write(request(port, bearer, body).toByteArray())
            val until = System.nanoTime() + EXCHANGE_NS
            val read = ByteArrayOutputStream()
            val chunk = ByteArray(CHUNK)
            var n = 0
            while (n >= 0) {
                check(System.nanoTime() < until) { "the server kept the connection open" }
                n = socket.getInputStream().read(chunk)
                if (n > 0) read.write(chunk, 0, n)
            }
            read.toString(Charsets.UTF_8.name())
        }
    val content = written.substringAfter("\r\n\r\n")
    val payload = content.lines().firstOrNull { it.startsWith(DATA) }?.removePrefix(DATA) ?: content
    return Json
        .parseToJsonElement(payload)
        .jsonObject
        .getValue("result")
        .jsonObject
}

/** The result of `tools/call` of [tool] with [arguments] (a JSON object), as [mcpResult]. */
internal fun toolCall(
    port: Int,
    bearer: String,
    tool: String,
    arguments: String,
): JsonObject = mcpResult(port, bearer, toolCallBody(tool, arguments))

/**
 * The HTTP status the server on 127.0.0.1:[port] answers `tools/call` of [tool] with [arguments]
 * sent with [bearer]: 401 when it does not take the token. `null` when the connection closes first.
 */
internal fun toolCallStatus(
    port: Int,
    bearer: String,
    tool: String,
    arguments: String,
): Int? =
    connect(port).use { socket ->
        socket.getOutputStream().write(request(port, bearer, toolCallBody(tool, arguments)).toByteArray())
        statusOf(socket)
    }

/** A JSON-RPC `tools/call` of [tool] with [arguments]. */
private fun toolCallBody(
    tool: String,
    arguments: String,
): String = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}"""

/** The HTTP request posting [body] with [bearer] to 127.0.0.1:[port], the connection closed after. */
private fun request(
    port: Int,
    bearer: String,
    body: String,
): String =
    "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $bearer\r\n" +
        "Content-Type: application/json\r\nMCP-Protocol-Version: 2025-11-25\r\nConnection: close\r\n" +
        "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"

/** Whether a tool's result is an error. */
internal fun JsonObject.isError(): Boolean = this["isError"]?.jsonPrimitive?.content == "true"

/** The text of a tool's result, its one content block. */
internal fun JsonObject.text(): String =
    getValue("content")
        .jsonArray
        .single()
        .jsonObject
        .getValue("text")
        .jsonPrimitive.content

private const val DATA = "data: "
private const val CHUNK = 4096
private const val EXCHANGE_NS = 10_000_000_000L
