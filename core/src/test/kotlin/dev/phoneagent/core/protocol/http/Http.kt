package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.McpExchanges
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Requests as a client writes them, and the server's answers read back. */
internal object Http {
    /** A well-formed token of low entropy (no secret scanner mistakes it for one). */
    val TOKEN = "testtoken" + "A".repeat(TokenDigest.TOKEN_LENGTH - "testtoken".length)
    const val PORT = ToolServerConfig.DEFAULT_PORT

    /** What every admitted request carries. */
    val BASE: List<Pair<String, String>> =
        listOf("Host" to "127.0.0.1:$PORT", "Authorization" to "Bearer $TOKEN", "Content-Type" to "application/json")

    /** A request head: the request line and [headers], then the empty line. */
    fun head(
        headers: List<Pair<String, String>>,
        method: String = "POST",
        target: String = "/mcp",
    ): String = "$method $target HTTP/1.1\r\n" + headers.joinToString("") { (n, v) -> "$n: $v\r\n" } + "\r\n"

    /** A POST of [body] with [BASE], [extra] and its `Content-Length`. */
    fun post(
        body: String,
        extra: List<Pair<String, String>> = emptyList(),
        base: List<Pair<String, String>> = BASE,
    ): String = head(base + extra + ("Content-Length" to "${body.toByteArray().size}")) + body

    /** A modern `tools/list` as request [id]. */
    fun list(
        id: Int = 1,
        extra: List<Pair<String, String>> = emptyList(),
    ): String =
        post(
            McpExchanges.body("tools/list", McpExchanges.meta(), "$id"),
            listOf("MCP-Protocol-Version" to McpExchanges.MODERN, "Mcp-Method" to "tools/list") + extra,
        )

    /** A modern `tools/call` of [tool] with [arguments] (JSON object text) as request [id]. */
    fun call(
        tool: String,
        arguments: String = """{"reason":"看一下"}""",
        id: Int = 1,
        progress: String? = null,
    ): String {
        val extra = progress?.let { ""","progressToken":$it""" }.orEmpty()
        val params = """${McpExchanges.meta(extra = extra)},"name":"$tool","arguments":$arguments"""
        return post(
            McpExchanges.body("tools/call", params, "$id"),
            listOf("MCP-Protocol-Version" to McpExchanges.MODERN, "Mcp-Method" to "tools/call", "Mcp-Name" to tool),
        )
    }

    /** A legacy (2025-11-25) request or notification body [body]. */
    fun legacy(body: String): String = post(body, listOf("MCP-Protocol-Version" to "2025-11-25"))

    /**
     * One answer: [status], [headers] (names lowercased) and [body]; an event stream's body runs to
     * the end of what was written.
     */
    data class Answer(
        val status: Int,
        val headers: Map<String, String>,
        val body: String,
    ) {
        /** The body as JSON. */
        fun json(): JsonObject = Json.parseToJsonElement(body) as JsonObject

        /** The `data:` payloads of the event stream, as JSON. */
        fun events(): List<JsonObject> =
            body
                .split("\n\n")
                .filter { it.startsWith("event: message\ndata: ") }
                .map { Json.parseToJsonElement(it.removePrefix("event: message\ndata: ")) as JsonObject }

        /** How many keep-alive comments the event stream has. */
        fun keepAlives(): Int = body.split("\n\n").count { it == ":" }
    }

    /** The answers in [written], in order; `100 Continue` included. */
    fun answers(written: String): List<Answer> {
        val bytes = written.toByteArray(Charsets.UTF_8)
        val answers = mutableListOf<Answer>()
        var at = 0
        while (at < bytes.size) {
            val end = indexOf(bytes, at)
            val lines = String(bytes, at, end - at, Charsets.US_ASCII).split("\r\n")
            val headers = lines.drop(1).associate { it.substringBefore(": ").lowercase() to it.substringAfter(": ") }
            val length =
                headers["content-length"]?.toInt() ?: if (lines[0].contains(" 100 ")) 0 else bytes.size - end - 4
            answers += Answer(lines[0].split(' ')[1].toInt(), headers, String(bytes, end + 4, length, Charsets.UTF_8))
            at = end + 4 + length
        }
        return answers
    }

    private fun indexOf(
        bytes: ByteArray,
        from: Int,
    ): Int {
        var i = from
        while (!bytes.copyOfRange(i, i + 4).contentEquals(HEAD_END)) i += 1
        return i
    }

    private val HEAD_END = "\r\n\r\n".toByteArray()
}
