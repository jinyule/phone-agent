package dev.phoneagent.app.model.setup

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamedLineTest {
    /** What [StreamedLine] of [bytes] writes, and the length it gives. */
    private fun written(bytes: Long): Pair<String, Long> {
        val body = StreamedLine(bytes)
        val sink = Buffer()
        body.writeTo(sink)
        return sink.readUtf8() to body.contentLength
    }

    @Test
    fun oneLineOfThatLengthThenAnEmptyLine() {
        assertEquals(
            listOf(
                "the field name alone" to ("data: \n\n" to 8L),
                "one x" to ("data: x\n\n" to 9L),
                "past one chunk" to ("data: " + "x".repeat(8200 - 6) + "\n\n" to 8202L),
            ),
            listOf(
                "the field name alone" to written(6),
                "one x" to written(7),
                "past one chunk" to written(8200),
            ),
        )
    }
}
