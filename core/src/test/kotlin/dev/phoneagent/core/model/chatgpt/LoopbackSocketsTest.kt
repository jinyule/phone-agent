package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * The callback server on real sockets: bound to 127.0.0.1 only, a browser-like round trip, and
 * the port closed however the wait ends. Every test has an overall time limit.
 */
@Suppress("InjectDispatcher") // Real sockets: the server and the clients need real threads.
class LoopbackSocketsTest {
    private val page = CallbackPage("Sign-in", "Received")

    private fun server(
        listener: SocketListener,
        time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ) = LoopbackServer(listener, CallbackExpectation(STATE, Authorization.NewRegistration), page, time)

    /** A socket connected to [port] within 10 s, whose reads wait at most 10 s. */
    private fun connect(port: Int): Socket =
        Socket().apply {
            connect(InetSocketAddress("127.0.0.1", port), 10_000)
            soTimeout = 10_000
        }

    private fun refused(port: Int) {
        assertThrows<ConnectException> { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 2_000) } }
    }

    private fun otherAddresses(): List<InetAddress> =
        NetworkInterface
            .networkInterfaces()
            .toList()
            .flatMap { it.inetAddresses.toList() }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }

    private fun tryConnect(address: InetSocketAddress) {
        try {
            Socket().use { it.connect(address, 2_000) }
        } catch (expected: IOException) {
            // Refused or unreachable: nothing listens there for us.
        }
    }

    private fun Socket.exchange(request: String): String {
        getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        return getInputStream().readBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun `it listens on 127 0 0 1 only, on a port the system picks`() =
        runBlocking {
            withTimeout(60.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                try {
                    assertEquals(InetAddress.getByName("127.0.0.1"), listener.address)
                    assertTrue(listener.port in 1..65535)
                    assertEquals("http://127.0.0.1:${listener.port}/auth/callback", server(listener).redirectUri)
                    // A VPN or proxy may take connections to any address itself; what counts is
                    // that none of them reaches this listener.
                    for (address in otherAddresses()) {
                        tryConnect(InetSocketAddress(address, listener.port))
                        assertEquals(null, listener.accept(300.milliseconds), "reachable on $address")
                    }
                    connect(
                        listener.port,
                    ).use { assertTrue(listener.accept(10.seconds) != null, "reachable on 127.0.0.1") }
                } finally {
                    listener.close()
                }
            }
        }

    @Test
    fun `a browser-like request gets the page and ends the attempt, then the port is closed`() =
        runBlocking {
            withTimeout(30.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                val waiting = async(Dispatchers.Default) { server(listener).await() }
                val reply =
                    async(Dispatchers.IO) {
                        connect(listener.port).use {
                            it.exchange(
                                "GET /auth/callback?code=c&state=$STATE&client_id=oaiapp_x HTTP/1.1\r\n" +
                                    "Host: 127.0.0.1:${listener.port}\r\nUser-Agent: test\r\nAccept: text/html\r\n\r\n",
                            )
                        }
                    }
                val outcome = assertInstanceOf(CallbackOutcome.Answered::class.java, waiting.await())
                assertEquals("c", assertInstanceOf(CallbackResult.Authorized::class.java, outcome.result).code)
                val text = reply.await()
                assertTrue(text.startsWith("HTTP/1.1 200 OK\r\n"), text)
                assertTrue(text.endsWith("<p>Received</p></body></html>"), text)
                refused(listener.port)
            }
        }

    @Test
    fun `a served connection is no longer kept by the listener`() =
        runBlocking {
            withTimeout(60.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                val waiting = async(Dispatchers.Default) { server(listener).await() }
                try {
                    repeat(20) {
                        withContext(Dispatchers.IO) {
                            connect(listener.port).use {
                                val reply =
                                    it.exchange(
                                        "GET /other HTTP/1.1\r\nHost: 127.0.0.1:${listener.port}\r\n\r\n",
                                    )
                                assertTrue(reply.startsWith("HTTP/1.1 404 "), reply)
                            }
                        }
                    }
                    assertEquals(0, listener.held, "served connections are let go once closed")
                } finally {
                    waiting.cancel()
                    waiting.join()
                }
                refused(listener.port)
            }
        }

    @Test
    fun `cancelling a wait for connections closes the port`() =
        runBlocking {
            withTimeout(30.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                val waiting = async(Dispatchers.Default) { server(listener).await() }
                connect(
                    listener.port,
                ).use { it.exchange("GET /x HTTP/1.1\r\nHost: 127.0.0.1:${listener.port}\r\n\r\n") }
                waiting.cancel()
                waiting.join()
                refused(listener.port)
            }
        }

    @Test
    fun `cancelling while a connection is read closes it and the port`() =
        runBlocking {
            withTimeout(30.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                val accepted = CountDownLatch(1)
                val observed =
                    object : CallbackListener by listener {
                        override suspend fun accept(timeout: kotlin.time.Duration): CallbackConnection? =
                            listener.accept(timeout).also { accepted.countDown() }
                    }
                val waiting =
                    async(Dispatchers.Default) {
                        LoopbackServer(
                            observed,
                            CallbackExpectation(STATE, Authorization.NewRegistration),
                            page,
                            TimeSource.Monotonic,
                        ).await()
                    }
                connect(listener.port).use { client ->
                    client.getOutputStream().write("GET /auth/callback?code=c".toByteArray())
                    assertTrue(accepted.await(10, TimeUnit.SECONDS))
                    waiting.cancel()
                    waiting.join()
                    // Closed with the client's bytes unread, the server's side may reset instead of ending.
                    val end = runCatching { client.getInputStream().read() }
                    assertTrue(
                        end.getOrNull() == -1 || end.exceptionOrNull() is SocketException,
                        "the server's side is closed: $end",
                    )
                }
                refused(listener.port)
            }
        }

    @Test
    fun `an attempt whose time is up closes the port`() =
        runBlocking {
            withTimeout(30.seconds) {
                val time = TestTimeSource()
                val listener = SocketListener.bind(Dispatchers.IO)
                val server = server(listener, time)
                time += 10.minutes
                assertSame(CallbackOutcome.Expired, server.await())
                refused(listener.port)
            }
        }

    @Test
    fun `a socket connection reads with a timeout, and ends once closed`() =
        runBlocking {
            withTimeout(30.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                try {
                    connect(listener.port).use { client ->
                        val connection = listener.accept(10.seconds)!!
                        val buffer = ByteArray(16)
                        assertEquals(
                            0,
                            connection.read(buffer, 0, buffer.size, 50.milliseconds),
                            "nothing came in time",
                        )
                        client.getOutputStream().write("ab".toByteArray())
                        assertEquals(2, connection.read(buffer, 0, buffer.size, 10.seconds))
                        assertTrue(connection.write("ok".toByteArray()))
                        assertEquals('o'.code, client.getInputStream().read())
                        connection.close()
                        assertEquals(-1, connection.read(buffer, 0, buffer.size, 10.seconds))
                        assertFalse(connection.write("x".toByteArray()))
                    }
                } finally {
                    listener.close()
                }
            }
        }

    @Test
    fun `accepting gives null when nobody connects in time, and fails once closed`() =
        runBlocking {
            withTimeout(30.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                assertEquals(null, listener.accept(50.milliseconds))
                listener.close()
                assertThrows<IOException> { listener.accept(10.seconds) }
                refused(listener.port)
            }
        }

    @Test
    fun `closing the listener closes the connections it accepted, also one it accepts afterwards`() =
        runBlocking {
            withTimeout(30.seconds) {
                val listener = SocketListener.bind(Dispatchers.IO)
                connect(listener.port).use { client ->
                    listener.accept(10.seconds)
                    listener.close()
                    assertEquals(-1, client.getInputStream().read())
                }
                val late = Socket()
                assertSame(SocketListener.Accept.Closed, listener.kept(late))
                assertTrue(late.isClosed)
            }
        }

    private companion object {
        const val STATE = "socket-state"
    }
}
