package dev.phoneagent.eval.mcp

import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Event stream framing (WHATWG HTML §9.2.6, as far as an MCP server uses it). */
class EventStreamTest {
    private fun events(
        text: String,
        maxLineBytes: Long = MAX_LINE_BYTES,
    ): List<StreamEvent> {
        val stream = EventStream(Buffer().writeUtf8(text), maxLineBytes)
        return generateSequence { stream.next() }.toList()
    }

    @Test
    fun `a blank line ends each event, which is a message unless it names its type`() {
        assertEquals(
            listOf(StreamEvent("message", "a"), StreamEvent("ping", "b"), StreamEvent("message", "c")),
            events("data: a\n\nevent: ping\ndata: b\n\ndata: c\n\n"),
        )
    }

    @Test
    fun `data lines join with line feeds, and one space after the colon is dropped`() {
        assertEquals(listOf(StreamEvent("message", "x\n y\nz\n")), events("data:x\ndata:  y\ndata: z\ndata\n\n"))
    }

    @Test
    fun `CRLF ends lines too`() {
        assertEquals(
            listOf(StreamEvent("message", "a"), StreamEvent("message", "b")),
            events("data: a\r\n\r\ndata: b\r\n\r\n"),
        )
    }

    @Test
    fun `comments, ids, retries, other fields and events without data are skipped`() {
        assertEquals(
            listOf(StreamEvent("message", "a")),
            events(":\n\n: keep-alive\nid: 7\nretry: 10\nfoo: bar\n\nevent: x\n\ndata: a\n\n"),
        )
    }

    @Test
    fun `an event's type does not carry over to the next one, even one without data`() {
        assertEquals(listOf(StreamEvent("message", "b")), events("event: x\n\ndata: b\n\n"))
    }

    @Test
    fun `what follows the last blank line is no event`() {
        assertEquals(listOf(StreamEvent("message", "a")), events("data: a\n\ndata: b\n"))
        assertEquals(listOf(StreamEvent("message", "a")), events("data: a\n\ndata: b"))
        assertNull(EventStream(Buffer()).next())
    }

    @Test
    fun `a line past the limit fails, one at it is read`() {
        assertEquals(listOf(StreamEvent("message", "12345")), events("data:12345\n\n", maxLineBytes = 10))
        assertEquals(listOf(StreamEvent("message", "12345")), events("data:12345\r\n\n", maxLineBytes = 11))
        assertThrows<McpException> { events("data:123456\n\n", maxLineBytes = 10) }
        assertThrows<McpException> { events("data:1234567890", maxLineBytes = 10) }
        assertEquals(emptyList<StreamEvent>(), events("data:12345", maxLineBytes = 10))
    }
}
