package dev.phoneagent.app.model.setup

import mockwebserver3.MockResponseBody
import okio.BufferedSink

/**
 * A reply body of one event-stream line [bytes] long, its terminator not counted, and an empty
 * line after it: `data: ` and then `x`s. It is written as it is sent and held nowhere whole, so a
 * line past a limit of megabytes costs the test's heap only what the reader under test keeps.
 */
internal class StreamedLine(
    private val bytes: Long,
) : MockResponseBody {
    init {
        require(bytes >= PREFIX.size) { "a line starts with ${PREFIX.size} bytes of field name: $bytes" }
    }

    override val contentLength: Long get() = bytes + END.size

    override fun writeTo(sink: BufferedSink) {
        sink.write(PREFIX)
        val chunk = ByteArray(CHUNK_BYTES) { 'x'.code.toByte() }
        var left = bytes - PREFIX.size
        while (left > 0) {
            val count = minOf(left, CHUNK_BYTES.toLong()).toInt()
            sink.write(chunk, 0, count)
            left -= count
        }
        sink.write(END)
    }
}

private val PREFIX = "data: ".encodeToByteArray()
private val END = "\n\n".encodeToByteArray()
private const val CHUNK_BYTES = 8192
