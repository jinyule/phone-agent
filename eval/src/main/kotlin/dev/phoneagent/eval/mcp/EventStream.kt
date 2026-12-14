package dev.phoneagent.eval.mcp

import okio.BufferedSource

/**
 * One server-sent event.
 *
 * @property type the `event` field, `message` when the event has none.
 * @property data its `data` lines, joined with line feeds.
 */
internal data class StreamEvent(
    val type: String,
    val data: String,
)

/**
 * Reads the events of an event stream from [source] (WHATWG HTML §9.2.6, the part an MCP server
 * uses): lines end with LF or CRLF; `field: value`, one space after the colon dropped; `data`
 * lines add to the event's data, `event` sets its type; comments (`:`), `id`, `retry` and other
 * fields are skipped. A blank line ends an event, which counts only if it has a `data` line. What
 * the stream holds after its last blank line is no event: a stream that ends there was cut.
 *
 * A line longer than [maxLineBytes] fails the read ([McpException]): the server's events are its
 * results, whose screenshots are far smaller, and nothing past the limit is buffered.
 */
internal class EventStream(
    private val source: BufferedSource,
    private val maxLineBytes: Long = MAX_LINE_BYTES,
) {
    /** The next event, or `null` when the stream ended. */
    fun next(): StreamEvent? {
        var type = MESSAGE
        val data = mutableListOf<String>()
        while (true) {
            val line = line() ?: return null
            if (line.isEmpty()) {
                if (data.isNotEmpty()) return StreamEvent(type, data.joinToString("\n"))
                type = MESSAGE
                continue
            }
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "data" -> data += value
                "event" -> type = value
            }
        }
    }

    /** The next line without its end, or `null` when the stream ended (inside a line or not). */
    private fun line(): String? {
        val end = source.indexOf(LF, 0, maxLineBytes + 1)
        return when {
            end >= 0 -> source.readUtf8(end).removeSuffix("\r").also { source.skip(1) }
            source.buffer.size > maxLineBytes -> throw McpException("an event line is longer than $maxLineBytes bytes")
            else -> null
        }
    }
}

private const val LF: Byte = '\n'.code.toByte()
private const val MESSAGE = "message"

/** 32 MiB: far above a screenshot in base64, far below what the harness's heap holds. */
internal const val MAX_LINE_BYTES: Long = 32L * 1024 * 1024
