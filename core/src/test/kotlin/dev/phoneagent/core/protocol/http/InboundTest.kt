@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol.http

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Reading heads and bodies within their deadlines, and the limits on a head (D15). */
class InboundTest {
    private val idle = 30.seconds
    private val deadline = 10.seconds

    private fun TestScope.inbound(connection: FakeConnection) = Inbound(connection, testScheduler.timeSource)

    private fun HeadRead.text(): String = String((this as HeadRead.Bytes).bytes, Charsets.ISO_8859_1)

    private fun status(read: Any): Int = (read as Refusal).status

    @Test
    fun `a head across chunks, and what follows it stays for the next`() =
        runTest {
            val connection = FakeConnection()
            val inbound = inbound(connection)
            connection.send("POST /mcp HTTP/1.1\r")
            connection.send("\nA: b\r\n\r")
            connection.send("\nbodyGET / HTTP/1.1\r\n\r\n")
            assertEquals("POST /mcp HTTP/1.1\r\nA: b", inbound.head(idle, deadline).text())
            assertTrue(inbound.buffered())
            assertEquals("body", String((inbound.body(4, deadline) as BodyRead.Bytes).bytes))
            assertTrue(inbound.buffered(), "the next request came already")
            assertEquals("GET / HTTP/1.1", inbound.head(idle, deadline).text())
            assertFalse(inbound.buffered())
        }

    @Test
    fun `a CR not followed by LF, or an LF not after CR, is refused at once`() =
        runTest {
            for (head in listOf(
                "POST / HTTP/1.1\nA: b\r\n\r\n",
                "POST / HTTP/1.1\r\nA: b\rc\r\n\r\n",
                "\n",
                "A\r\r\n",
            )) {
                val connection = FakeConnection()
                connection.send(head)
                assertEquals(BAD_REQUEST, status(inbound(connection).head(idle, deadline)), head)
            }
            val split = FakeConnection()
            split.send("POST / HTTP/1.1\r")
            split.send("A: b\r\n\r\n")
            assertEquals(BAD_REQUEST, status(inbound(split).head(idle, deadline)), "a bare CR across chunks")
        }

    @Test
    fun `a head must fit in the limit, its final empty line included`() =
        runTest {
            val line = "POST / HTTP/1.1\r\nX: "
            val fits = line + "a".repeat(ToolServerConfig.MAX_HEAD_BYTES - line.length - 4) + "\r\n\r\n"
            val connection = FakeConnection()
            connection.send(fits)
            assertEquals(fits.length - 4, inbound(connection).head(idle, deadline).text().length)

            val over = FakeConnection()
            over.send(line + "a".repeat(ToolServerConfig.MAX_HEAD_BYTES - line.length - 3) + "\r\n\r\n")
            assertEquals(HEADERS_TOO_LARGE, status(inbound(over).head(idle, deadline)))
        }

    @Test
    fun `no first byte within the idle time, or the stream ending, means nobody to answer`() =
        runTest {
            val silent = FakeConnection()
            val waited = async { inbound(silent).head(idle, deadline) }
            runCurrent()
            assertEquals(listOf(idle), silent.timeouts)
            assertSame(Gone, waited.await())
            assertEquals(idle.inWholeMilliseconds, currentTime)

            val ended = FakeConnection()
            ended.end()
            assertSame(Gone, inbound(ended).head(idle, deadline))

            val inside = FakeConnection()
            inside.send("POST / HT")
            inside.end()
            assertSame(Gone, inbound(inside).head(idle, deadline), "ended inside a head")
        }

    @Test
    fun `a head trickling in a byte a second is cut at its deadline, counted from its first byte`() =
        runTest {
            val connection = FakeConnection()
            val head = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:47311\r\n\r\n"
            launch {
                delay(5.seconds)
                for (b in head.toByteArray()) {
                    connection.send(byteArrayOf(b))
                    delay(1.seconds)
                }
            }
            assertEquals(REQUEST_TIMEOUT, status(inbound(connection).head(idle, deadline)))
            assertEquals((5.seconds + deadline).inWholeMilliseconds, currentTime, "one deadline for the whole head")
            assertTrue(
                connection.timeouts
                    .drop(1)
                    .zipWithNext()
                    .all { (a, b) -> b < a },
                "each read waits for less",
            )
        }

    @Test
    fun `a read that ends at the deadline leaves no time for another`() =
        runTest {
            val connection = FakeConnection()
            connection.readTime = 1.seconds
            connection.readMax = 1
            connection.send("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:47311\r\n\r\n")
            assertEquals(REQUEST_TIMEOUT, status(inbound(connection).head(idle, deadline)))
            assertEquals(11_000, currentTime, "the first byte at 1 s, the deadline 10 s later")
            assertEquals(11, connection.timeouts.size, "no read at the deadline itself")
        }

    @Test
    fun `an empty line before the request line stays in the head, for the parser to refuse`() =
        runTest {
            val connection = FakeConnection()
            connection.send("\r\nGET / HTTP/1.1\r\n\r\n")
            assertEquals("\r\nGET / HTTP/1.1", inbound(connection).head(idle, deadline).text())
            assertEquals(BAD_REQUEST, (HttpHead.parse("\r\nGET / HTTP/1.1".toByteArray()) as Refusal).status)
        }

    @Test
    fun `a head that comes in time is read, however it trickles`() =
        runTest {
            val connection = FakeConnection()
            launch {
                for (b in "GET / HTTP/1.1\r\n\r\n".toByteArray()) {
                    connection.send(byteArrayOf(b))
                    delay(500.milliseconds)
                }
            }
            assertEquals("GET / HTTP/1.1", inbound(connection).head(idle, deadline).text())
        }

    @Test
    fun `a body is read within its deadline, the buffered part first`() =
        runTest {
            val connection = FakeConnection()
            val inbound = inbound(connection)
            connection.send("GET / HTTP/1.1\r\n\r\nab")
            inbound.head(idle, deadline)
            launch {
                delay(3.seconds)
                connection.send("cd")
                delay(3.seconds)
                connection.send("e")
            }
            assertEquals("abcde", String((inbound.body(5, deadline) as BodyRead.Bytes).bytes))
            assertEquals(6_000, currentTime)
            assertEquals("", String((inbound.body(0, deadline) as BodyRead.Bytes).bytes), "an empty body reads nothing")
        }

    @Test
    fun `a body cut at its deadline is refused, one whose stream ends is gone`() =
        runTest {
            val slow = FakeConnection()
            launch {
                repeat(20) {
                    slow.send("x")
                    delay(1.seconds)
                }
            }
            assertEquals(REQUEST_TIMEOUT, status(inbound(slow).body(20, deadline)))
            assertEquals(deadline.inWholeMilliseconds, currentTime)

            val ended = FakeConnection()
            ended.send("x")
            ended.end()
            assertSame(Gone, inbound(ended).body(2, deadline))
        }

    @Test
    fun `draining reads until the stream ends or the time is up`() =
        runTest {
            val ending = FakeConnection()
            ending.send("rest of a body")
            ending.end()
            inbound(ending).drain(1.seconds)
            assertEquals(0, currentTime)

            val open = FakeConnection()
            launch {
                repeat(5) {
                    open.send("x")
                    delay(300.milliseconds)
                }
            }
            inbound(open).drain(1.seconds)
            assertEquals(1_000, currentTime)
        }

    @Test
    fun `waiting for anything ends at a byte or at the end of the stream`() =
        runTest {
            val sends = FakeConnection()
            val one = async { inbound(sends).awaitAny() }
            runCurrent()
            assertFalse(one.isCompleted)
            sends.send("G")
            runCurrent()
            assertTrue(one.isCompleted)

            val ends = FakeConnection()
            val two = async { inbound(ends).awaitAny() }
            runCurrent()
            ends.end()
            runCurrent()
            assertTrue(two.isCompleted)
        }
}
