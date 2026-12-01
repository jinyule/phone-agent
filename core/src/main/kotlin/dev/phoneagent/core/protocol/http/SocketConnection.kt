package dev.phoneagent.core.protocol.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.time.Duration

/**
 * A [Connection] over a blocking [socket]. Each read and write runs on [io]; a read
 * waits at most its timeout (`SO_TIMEOUT`). A blocking socket call cannot be interrupted, so
 * cancelling one closes the socket, which ends it.
 */
internal class SocketConnection(
    private val socket: Socket,
    private val io: CoroutineDispatcher,
) : Connection {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    override suspend fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
        timeout: Duration,
    ): Int =
        blocking {
            try {
                readWithin(timeout, into, offset, length)
            } catch (
                @Suppress("SwallowedException") late: SocketTimeoutException,
            ) {
                // Nothing came in time; the socket stays usable.
                0
            } catch (
                @Suppress("SwallowedException") failed: IOException,
            ) {
                // Reset or closed: the stream ended.
                END
            }
        }

    override suspend fun write(bytes: ByteArray): Boolean = blocking { written(bytes) }

    override fun endOutput() {
        try {
            socket.shutdownOutput()
        } catch (
            @Suppress("SwallowedException") closed: IOException,
        ) {
            // Already closed: there is no output to end.
        }
    }

    override fun close() {
        socket.close()
    }

    private fun readWithin(
        timeout: Duration,
        into: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        socket.soTimeout = timeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        return input.read(into, offset, length)
    }

    /** Writes [bytes] (the socket's stream is unbuffered): `false` when the client is gone. */
    private fun written(bytes: ByteArray): Boolean {
        try {
            output.write(bytes)
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // Reset or closed: the client is gone.
            return false
        }
        return true
    }

    @Suppress("SuspendFunSwallowedCancellation") // Rethrown: it only closes the socket first.
    private suspend fun <T> blocking(call: () -> T): T =
        coroutineScope {
            val running = async(io) { call() }
            try {
                running.await()
            } catch (cancelled: CancellationException) {
                // Cancelled while the call blocks: closing the socket is what ends it.
                socket.close()
                throw cancelled
            }
        }
}

private const val END = -1
