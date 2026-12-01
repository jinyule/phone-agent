package dev.phoneagent.core.protocol.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The connection over a real socket: timeouts, the end of the stream, and cancelling a blocked write. */
@Suppress("InjectDispatcher") // Real sockets: the I/O dispatcher is what production uses.
class SocketConnectionTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    /** The server's end and the client's end of one loopback connection. */
    private fun pair(small: Boolean = false): Pair<Socket, Socket> =
        ServerSocket(0, 1, loopback).use { listening ->
            val client = Socket()
            if (small) client.receiveBufferSize = 4096
            client.connect(listening.localSocketAddress)
            listening.accept().also { if (small) it.sendBufferSize = 4096 } to client
        }

    @Test
    fun `a read waits at most its timeout, reads what came, and sees the end of the stream`() =
        runBlocking {
            val (server, client) = pair()
            val connection = SocketConnection(server, Dispatchers.IO)
            val buffer = ByteArray(8)
            assertEquals(0, connection.read(buffer, 0, 8, 50.milliseconds), "nothing came in time")
            client.getOutputStream().write("hi".toByteArray())
            assertEquals(2, connection.read(buffer, 1, 7, 5.seconds))
            assertArrayEquals("hi".toByteArray(), buffer.copyOfRange(1, 3))
            client.close()
            assertEquals(-1, connection.read(buffer, 0, 8, 5.seconds), "the client closed")
            connection.close()
        }

    @Test
    fun `a closed connection reads the end, writes nothing, and has no output to end`() =
        runBlocking {
            val (server, client) = pair()
            val connection = SocketConnection(server, Dispatchers.IO)
            connection.close()
            assertTrue(server.isClosed)
            assertEquals(-1, connection.read(ByteArray(1), 0, 1, 1.seconds))
            assertFalse(connection.write("x".toByteArray()))
            connection.endOutput()
            client.close()
        }

    @Test
    fun `what is written reaches the client, which then sees the output end`() =
        runBlocking {
            val (server, client) = pair()
            val connection = SocketConnection(server, Dispatchers.IO)
            assertTrue(connection.write("answer".toByteArray()))
            connection.endOutput()
            client.soTimeout = 5_000
            assertEquals("answer", client.getInputStream().readBytes().decodeToString())
            assertFalse(server.isClosed, "reading goes on")
            connection.close()
            client.close()
        }

    @Test
    fun `a write that cannot finish closes the socket once cancelled`() =
        runBlocking {
            val (server, client) = pair(small = true)
            val connection = SocketConnection(server, Dispatchers.IO)
            val written = withTimeoutOrNull(500.milliseconds) { connection.write(ByteArray(64 * 1024 * 1024)) }
            assertNull(written, "the client reads nothing, so the write blocks")
            assertTrue(server.isClosed)
            client.close()
        }
}
