@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** [LoopbackServer] with a fake listener, in coroutine time: what ends an attempt, deadlines, answers. */
class LoopbackServerTest {
    private val listener = FakeCallbackListener(PORT)
    private val page = CallbackPage("Sign-in", "Received, go back to PhoneAgent")

    private fun TestScope.server(authorization: Authorization = Authorization.NewRegistration) =
        LoopbackServer(listener, CallbackExpectation(STATE, authorization), page, testScheduler.timeSource)

    private fun request(query: String) = "GET /auth/callback?$query HTTP/1.1\r\nHost: 127.0.0.1:$PORT\r\n\r\n"

    private val good = request("code=the-code&state=$STATE&client_id=oaiapp_issued")

    /** A callback with [code] for a new registration. */
    private fun issued(code: String) = request("code=$code&state=$STATE&client_id=oaiapp_test-issued")

    private fun authorized(outcome: CallbackOutcome) =
        assertInstanceOf(
            CallbackResult.Authorized::class.java,
            assertInstanceOf(CallbackOutcome.Answered::class.java, outcome).result,
        )

    private fun status(connection: FakeCallbackConnection) = connection.written.substringBefore("\r\n")

    @Test
    fun `the callback with the attempt's state ends it, answered with the page`() =
        runTest {
            val server = server()
            assertEquals("http://127.0.0.1:$PORT/auth/callback", server.redirectUri)
            val connection = listener.connect()
            connection.send(good)
            val result = authorized(server.await())
            assertEquals("the-code", result.code)
            assertEquals("oaiapp_issued", result.clientId.value)
            val body =
                "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" " +
                    "content=\"width=device-width, initial-scale=1\"><title>Sign-in</title></head>" +
                    "<body><p>Received, go back to PhoneAgent</p></body></html>"
            assertEquals(
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${body.length}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Referrer-Policy: no-referrer\r\n" +
                    "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'\r\n" +
                    "X-Frame-Options: DENY\r\n" +
                    "X-Content-Type-Options: nosniff\r\n" +
                    "Connection: close\r\n\r\n" + body,
                connection.written,
            )
            assertTrue(connection.closed)
            assertTrue(listener.closed)
        }

    @Test
    fun `the first callback ends the attempt, and one served alongside it is not answered with the page`() =
        runTest {
            listener.connect().send(request("code=first&state=$STATE&client_id=oaiapp_issued"))
            val second = listener.connect()
            second.send(request("code=second&state=$STATE&client_id=oaiapp_issued"))
            assertEquals("first", authorized(server().await()).code)
            assertTrue(status(second) in setOf("", "HTTP/1.1 400 Bad Request"), second.written)
            assertTrue(second.closed)
            assertTrue(listener.closed)
        }

    @Test
    fun `an OAuth error with the attempt's state ends it too`() =
        runTest {
            val connection = listener.connect()
            connection.send(request("error=access_denied&state=$STATE"))
            val outcome = assertInstanceOf(CallbackOutcome.Answered::class.java, server().await())
            assertEquals("access_denied", assertInstanceOf(CallbackResult.Denied::class.java, outcome.result).error)
            assertEquals("HTTP/1.1 200 OK", status(connection))
        }

    @Test
    fun `an OAuth error ends it even when its description or URI is out of range`() =
        runTest {
            val extras =
                listOf("&error_description=test-quoted%22", "&error_description=test-%C3%A9", "&error_uri=test-%5B")
            val seen =
                extras.map { extra ->
                    val listener = FakeCallbackListener(PORT)
                    val connection = listener.connect()
                    connection.send(request("error=access_denied&state=$STATE$extra"))
                    val start = currentTime
                    val expected = CallbackExpectation(STATE, Authorization.NewRegistration)
                    val outcome = LoopbackServer(listener, expected, page, testScheduler.timeSource).await()
                    val denied = ((outcome as? CallbackOutcome.Answered)?.result as? CallbackResult.Denied)?.error
                    "$extra: $denied in ${currentTime - start} ms, ${status(connection)}"
                }
            assertEquals(extras.map { "$it: access_denied in 0 ms, HTTP/1.1 200 OK" }, seen)
        }

    @Test
    fun `requests that do not end the attempt are answered and it goes on`() =
        runTest {
            val line = "GET /auth/callback?code=c&state=$STATE&client_id=oaiapp_issued HTTP/1.1\r\n"
            val refused =
                listOf(
                    request("code=c&state=other&client_id=oaiapp_issued") to "400 Bad Request",
                    request("code=c&state=$STATE") to "400 Bad Request",
                    request("code=c&state=$STATE&client_id=dynamic_agent_client") to "400 Bad Request",
                    request("code=c&state=$STATE&state=$STATE&client_id=oaiapp_issued") to "400 Bad Request",
                    request("code=c&error=e&state=$STATE&client_id=oaiapp_issued") to "400 Bad Request",
                    request("code=c%zz&state=$STATE&client_id=oaiapp_issued") to "400 Bad Request",
                    request("code=c%01&state=$STATE&client_id=oaiapp_issued") to "400 Bad Request",
                    request("code=c&state=$STATE&client_id=oaiapp_issued&error_description=%22") to "400 Bad Request",
                    "$line\r\n" to "400 Bad Request",
                    "${line}Host: localhost:$PORT\r\n\r\n" to "400 Bad Request",
                    "GET /favicon.ico HTTP/1.1\r\nHost: 127.0.0.1:$PORT\r\n\r\n" to "404 Not Found",
                    "GET /auth/callback?a=b HTTP/1.1\nHost: x\n\n" to "400 Bad Request",
                    "\r\n" + good to "400 Bad Request",
                )
            val connections = refused.map { (head, _) -> listener.connect().also { it.send(head) } }
            val last = listener.connect()
            last.send(good)
            assertEquals("the-code", authorized(server().await()).code)
            connections.zip(refused).forEach { (connection, case) ->
                assertEquals("HTTP/1.1 ${case.second}", status(connection), case.first)
                assertTrue(connection.closed)
                listOf("the-code", STATE, "c%zz").forEach { assertFalse(it in connection.written, it) }
            }
        }

    @Test
    fun `a refusal echoes nothing of the request and carries the same headers`() =
        runTest {
            val connection = listener.connect()
            connection.send(request("code=echo-me&state=wrong-state&client_id=oaiapp_issued"))
            listener.connect().send(good)
            server().await()
            assertEquals(
                "HTTP/1.1 400 Bad Request\r\n" +
                    "Content-Type: text/plain; charset=utf-8\r\n" +
                    "Content-Length: 11\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Referrer-Policy: no-referrer\r\n" +
                    "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'\r\n" +
                    "X-Frame-Options: DENY\r\n" +
                    "X-Content-Type-Options: nosniff\r\n" +
                    "Connection: close\r\n\r\nBad Request",
                connection.written,
            )
        }

    @Test
    fun `a returning sign-in takes a callback without a client id, and refuses another client id`() =
        runTest {
            val saved = ClientId.parse("oaiapp_saved")!!
            val other = listener.connect()
            other.send(request("code=c1&state=$STATE&client_id=oaiapp_other"))
            listener.connect().send(request("code=c2&state=$STATE"))
            val result = authorized(server(Authorization.Returning(saved, null, null, consent = false)).await())
            assertEquals("c2", result.code)
            assertEquals(saved, result.clientId)
            assertEquals("HTTP/1.1 400 Bad Request", status(other))
        }

    @Test
    fun `a head trickling in is cut at its connection's deadline, counted from the accept`() =
        runTest {
            val server = server()
            val slow = listener.connect()
            val waiting = async { server.await() }
            launch {
                for (c in good) {
                    slow.send(c.toString())
                    delay(1.seconds)
                }
            }
            advanceTimeBy(10.seconds)
            runCurrent()
            assertTrue(slow.closed, "closed at 10 s however the bytes trickle")
            assertEquals("", slow.written, "unanswered")
            assertTrue(slow.timeouts.zipWithNext().all { (a, b) -> b <= a }, "no read waits past the deadline")
            assertEquals(10.seconds, slow.timeouts.first())
            assertTrue(slow.timeouts.last() <= 1.seconds, "the last read waits for what is left")
            listener.connect().send(good)
            assertEquals("the-code", authorized(waiting.await()).code, "the next connection is served")
        }

    @Test
    fun `a head read as its connection's deadline passes does not take the callback`() =
        runTest {
            val time = TestTimeSource()
            val first = listener.connect()
            first.send(issued("test-late"))
            // The second connection opens only once the clock has passed the first one's deadline.
            val jumping = jumpingOnRead(first, time) { listener.connect().send(issued("test-in-time")) }
            val server = LoopbackServer(jumping, CallbackExpectation(STATE, Authorization.NewRegistration), page, time)
            assertEquals("test-in-time", authorized(withTimeout(5.seconds) { server.await() }).code)
            assertEquals("", first.written, "unanswered")
            assertTrue(first.closed)
        }

    @Test
    fun `a connection's deadline counts from its accept, not from when it is served`() =
        runTest {
            val time = TestTimeSource()
            val first = listener.connect()
            first.send(issued("test-late"))
            val second = listener.connect()
            second.send(issued("test-second"))
            // Both are accepted before the first one's read moves the clock past their deadline; a third opens after.
            val jumping = jumpingOnRead(first, time) { listener.connect().send(issued("test-third")) }
            val server = LoopbackServer(jumping, CallbackExpectation(STATE, Authorization.NewRegistration), page, time)
            assertEquals("test-third", authorized(withTimeout(5.seconds) { server.await() }).code)
            assertEquals("", first.written, "unanswered")
            assertEquals("", second.written, "its time was up before it was served")
            assertTrue(second.closed)
        }

    /**
     * [listener], but each read of [first] moves [time] on by that read's whole timeout, up to the
     * connection's deadline, and then runs [after], before it returns what it read.
     */
    private fun jumpingOnRead(
        first: FakeCallbackConnection,
        time: TestTimeSource,
        after: () -> Unit,
    ): CallbackListener =
        object : CallbackListener by listener {
            override suspend fun accept(timeout: Duration): CallbackConnection? =
                listener.accept(timeout)?.let { accepted ->
                    if (accepted === first) jumping(first, time, after) else accepted
                }
        }

    private fun jumping(
        connection: CallbackConnection,
        time: TestTimeSource,
        after: () -> Unit,
    ): CallbackConnection =
        object : CallbackConnection by connection {
            override suspend fun read(
                into: ByteArray,
                offset: Int,
                length: Int,
                timeout: Duration,
            ): Int {
                val n = connection.read(into, offset, length, timeout)
                time += timeout
                after()
                return n
            }
        }

    @Test
    fun `a silent connection does not hold up the callback, and is closed when the attempt ends`() =
        runTest {
            val silent = listener.connect()
            val next = listener.connect()
            next.send(good)
            val server = server()
            assertEquals("the-code", authorized(server.await()).code)
            assertEquals(0L, currentTime, "served alongside the silent one")
            assertTrue(silent.closed)
            assertEquals("", silent.written)
        }

    @Test
    fun `at most four connections are served at a time`() =
        runTest {
            val silent = List(4) { listener.connect() }
            listener.connect().send(good)
            assertEquals("the-code", authorized(server().await()).code)
            assertEquals(10.seconds.inWholeMilliseconds, currentTime, "the fifth waits for one of the four")
            assertTrue(silent.all { it.closed })
        }

    @Test
    fun `the number of connections served at a time is the configured one`() =
        runTest {
            val silent = listener.connect()
            listener.connect().send(good)
            val server =
                LoopbackServer(
                    listener,
                    CallbackExpectation(STATE, Authorization.NewRegistration),
                    page,
                    testScheduler.timeSource,
                    LoopbackLimits(connections = 1),
                )
            assertEquals("the-code", authorized(server.await()).code)
            assertEquals(10.seconds.inWholeMilliseconds, currentTime, "one at a time: after the silent one")
            assertTrue(silent.closed)
        }

    @Test
    fun `a connection ending before its head is closed unanswered`() =
        runTest {
            val gone = listener.connect()
            gone.send("GET /auth/call")
            gone.end()
            listener.connect().send(good)
            authorized(server().await())
            assertTrue(gone.closed)
            assertEquals("", gone.written)
        }

    @Test
    fun `the attempt ends when its time is up, also inside a connection`() =
        runTest {
            val server = server()
            val outcome = async { server.await() }
            advanceTimeBy(9.minutes + 55.seconds)
            val late = listener.connect()
            runCurrent()
            assertFalse(outcome.isCompleted)
            assertEquals(5.seconds, late.timeouts.single(), "a connection gets no more than the attempt has left")
            advanceTimeBy(5.seconds)
            runCurrent()
            assertTrue(outcome.isCompleted)
            assertSame(CallbackOutcome.Expired, outcome.await())
            assertEquals(10.minutes.inWholeMilliseconds, currentTime)
            assertTrue(late.closed)
            assertTrue(listener.closed)
        }

    @Test
    fun `waiting for connections uses up the attempt`() =
        runTest {
            assertSame(CallbackOutcome.Expired, server().await())
            assertEquals(10.minutes.inWholeMilliseconds, currentTime)
            assertEquals(listOf(10.minutes), listener.timeouts)
            assertTrue(listener.closed)
        }

    @Test
    fun `cancelling closes the listener and the connection being read`() =
        runTest {
            val server = server()
            val connection = listener.connect()
            connection.send("GET /auth/callback?code=c")
            val waiting = launch { server.await() }
            runCurrent()
            assertFalse(connection.closed)
            waiting.cancel()
            runCurrent()
            assertTrue(connection.closed)
            assertTrue(listener.closed)
        }

    @Test
    fun `a head may take 8 KiB with its empty line, no more`() =
        runTest {
            val prefix =
                "GET /auth/callback?code=c&state=$STATE&client_id=oaiapp_issued HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$PORT\r\nX: "
            val fits = prefix + "a".repeat(MAX_HEAD_BYTES - prefix.length - 4) + "\r\n\r\n"
            val over = prefix + "a".repeat(MAX_HEAD_BYTES - prefix.length - 3) + "\r\n\r\n"
            val tooLong = listener.connect()
            tooLong.send(over)
            listener.connect().send(fits)
            assertEquals("c", authorized(server().await()).code)
            assertEquals("HTTP/1.1 400 Bad Request", status(tooLong))
        }

    @Test
    fun `a bare CR or LF is refused at once`() =
        runTest {
            val heads = listOf("GET / HTTP/1.1\nHost: x\r\n\r\n", "GET / HTTP/1.1\r\nA: b\rc\r\n\r\n", "\n")
            val connections = heads.map { head -> listener.connect().also { it.send(head) } }
            listener.connect().send(good)
            server().await()
            connections.forEach { assertEquals("HTTP/1.1 400 Bad Request", status(it)) }
            assertEquals(0L, currentTime, "no waiting for more")
        }

    @Test
    fun `the callback ends the attempt even when its answer cannot be written`() =
        runTest {
            val connection = listener.connect()
            connection.failWrites = true
            connection.send(good)
            assertEquals("the-code", authorized(server().await()).code)
        }

    @Test
    fun `an answer slow to write is cut at its connection's deadline, and the callback still counts`() =
        runTest {
            val connection = listener.connect()
            connection.send(good)
            val slow =
                object : CallbackListener by listener {
                    override suspend fun accept(timeout: Duration): CallbackConnection? =
                        listener.accept(timeout)?.let { accepted ->
                            object : CallbackConnection by accepted {
                                override suspend fun write(bytes: ByteArray): Boolean {
                                    delay(11.seconds)
                                    return accepted.write(bytes)
                                }
                            }
                        }
                }
            val server =
                LoopbackServer(
                    slow,
                    CallbackExpectation(STATE, Authorization.NewRegistration),
                    page,
                    testScheduler.timeSource,
                )
            assertEquals("the-code", authorized(server.await()).code)
            assertEquals(10.seconds.inWholeMilliseconds, currentTime)
            assertEquals("", connection.written, "cut before it was written")
            assertTrue(connection.closed)
            assertTrue(listener.closed)
        }

    @Test
    fun `an answer begun 9 s after the accept is cut 10 s after the accept, and the callback still counts`() =
        runTest {
            val connection = listener.connect()
            var writeFrom = -1L
            val slow =
                object : CallbackListener by listener {
                    override suspend fun accept(timeout: Duration): CallbackConnection? =
                        listener.accept(timeout)?.let { accepted ->
                            object : CallbackConnection by accepted {
                                override suspend fun write(bytes: ByteArray): Boolean {
                                    writeFrom = currentTime
                                    delay(25.seconds)
                                    return accepted.write(bytes)
                                }
                            }
                        }
                }
            val server =
                LoopbackServer(
                    slow,
                    CallbackExpectation(STATE, Authorization.NewRegistration),
                    page,
                    testScheduler.timeSource,
                )
            val waiting = async { server.await() }
            advanceTimeBy(9.seconds)
            connection.send(good)
            // Bounded past the write's own 25 s: an answer never cut fails the time check below.
            val outcome = withTimeoutOrNull(40.seconds) { waiting.await() }
            assertEquals(10_000L, currentTime, "cut at the accept's deadline, not 10 s after the write began")
            assertEquals("the-code", outcome?.let { authorized(it).code })
            assertEquals(9_000L, writeFrom, "the head came in 9 s after the accept")
            assertEquals("", connection.written)
            assertTrue(connection.closed)
            assertTrue(listener.closed)
        }

    @Test
    fun `the page's text is escaped`() =
        runTest {
            val connection = listener.connect()
            connection.send(good)
            LoopbackServer(
                listener,
                CallbackExpectation(STATE, Authorization.NewRegistration),
                CallbackPage("<b>&\"'</b>", "<script>x</script>"),
                testScheduler.timeSource,
            ).await()
            assertTrue("<title>&lt;b&gt;&amp;&quot;&#39;&lt;/b&gt;</title>" in connection.written, connection.written)
            assertTrue("<p>&lt;script&gt;x&lt;/script&gt;</p>" in connection.written)
        }

    @Test
    fun `page text and limits are checked`() {
        assertThrows<IllegalArgumentException> { CallbackPage(" ", "m") }
        assertThrows<IllegalArgumentException> { CallbackPage("t", "") }
        assertThrows<IllegalArgumentException> { CallbackPage("t".repeat(CallbackPage.MAX_TEXT + 1), "m") }
        assertThrows<IllegalArgumentException> { CallbackPage("t", "m".repeat(CallbackPage.MAX_TEXT + 1)) }
        CallbackPage("t".repeat(CallbackPage.MAX_TEXT), "m".repeat(CallbackPage.MAX_TEXT))
        assertThrows<IllegalArgumentException> { LoopbackLimits(attempt = 0.milliseconds) }
        assertThrows<IllegalArgumentException> { LoopbackLimits(connection = (-1).seconds) }
        assertThrows<IllegalArgumentException> { LoopbackLimits(connections = 0) }
        assertThrows<IllegalArgumentException> { LoopbackLimits(connections = MAX_LOOPBACK_CONNECTIONS + 1) }
        assertEquals(MAX_LOOPBACK_CONNECTIONS, LoopbackLimits(connections = MAX_LOOPBACK_CONNECTIONS).connections)
        assertEquals(1, LoopbackLimits(connections = 1).connections)
    }

    private companion object {
        const val PORT = 47011
        const val STATE = "attempt-state"
    }
}
