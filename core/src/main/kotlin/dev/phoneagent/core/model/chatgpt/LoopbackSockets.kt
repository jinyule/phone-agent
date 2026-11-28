package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.time.Duration

/**
 * A [CallbackListener] on a server socket bound to the literal 127.0.0.1 (never all addresses or
 * IPv6), on a port the system picks. Blocking calls run on [io]; cancelling one closes the socket
 * it blocks on. It keeps every socket it accepted until that connection is closed, so [close]
 * ends all that are still open, also one accepted as a cancelled wait gave up on it.
 */
internal class SocketListener private constructor(
    private val server: ServerSocket,
    private val io: CoroutineDispatcher,
) : CallbackListener {
    /** Accepted sockets whose connection is not closed yet; guarded by itself, as is [closed]. */
    private val accepted = mutableListOf<Socket>()
    private var closed = false

    override val port: Int = server.localPort

    /** The next connection, `null` when none came in time; [IOException] once the listener is closed. */
    override suspend fun accept(timeout: Duration): CallbackConnection? =
        when (val got = blocking(io, ::close) { acceptWithin(timeout) }) {
            is Accept.Connected -> SocketConnection(got.socket, io, ::released)
            is Accept.TimedOut -> null
            is Accept.Closed -> throw IOException("the callback listener is closed")
        }

    private fun acceptWithin(timeout: Duration): Accept {
        val got =
            try {
                Accept.Connected(server.apply { soTimeout = millis(timeout) }.accept())
            } catch (
                @Suppress("SwallowedException") late: SocketTimeoutException,
            ) {
                // Nobody connected in time; the listener stays usable.
                Accept.TimedOut
            } catch (
                @Suppress("SwallowedException") ended: IOException,
            ) {
                // Closed: by close(), which a cancelled wait calls too.
                Accept.Closed
            }
        return if (got is Accept.Connected) kept(got.socket) else got
    }

    /** [socket] as accepted, kept for [close]; closed at once when the listener closed meanwhile. */
    internal fun kept(socket: Socket): Accept {
        val kept = synchronized(accepted) { !closed && accepted.add(socket) }
        if (!kept) socket.close()
        return if (kept) Accept.Connected(socket) else Accept.Closed
    }

    /** [socket] is closed by its connection: no longer kept. */
    private fun released(socket: Socket) {
        synchronized(accepted) { accepted.remove(socket) }
    }

    /** How many accepted sockets are kept, for [close]. */
    internal val held: Int get() = synchronized(accepted) { accepted.size }

    /** The address the listener is bound to. */
    internal val address: InetAddress get() = server.inetAddress

    override fun close() {
        val sockets =
            synchronized(accepted) {
                closed = true
                accepted.toList().also { accepted.clear() }
            }
        server.close()
        sockets.forEach(Socket::close)
    }

    /** What one accept gave. */
    internal sealed interface Accept {
        class Connected(
            val socket: Socket,
        ) : Accept

        data object TimedOut : Accept

        data object Closed : Accept
    }

    companion object {
        /** A listener on 127.0.0.1 and a free port; [IOException] when none can be bound. */
        fun bind(io: CoroutineDispatcher): SocketListener =
            SocketListener(ServerSocket(0, BACKLOG, InetAddress.getByAddress(LOOPBACK_BYTES)), io)
    }
}

/**
 * A [CallbackConnection] over an accepted [socket]; reads wait at most their timeout (`SO_TIMEOUT`).
 * Closing it tells [onClose] first, so the listener no longer keeps the socket once it is closed.
 */
internal class SocketConnection(
    private val socket: Socket,
    private val io: CoroutineDispatcher,
    private val onClose: (Socket) -> Unit,
) : CallbackConnection {
    override suspend fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
        timeout: Duration,
    ): Int = blocking(io, ::close) { readWithin(into, offset, length, timeout) }

    override suspend fun write(bytes: ByteArray): Boolean = blocking(io, ::close) { written(bytes) }

    override fun close() {
        onClose(socket)
        socket.close()
    }

    private fun readWithin(
        into: ByteArray,
        offset: Int,
        length: Int,
        timeout: Duration,
    ): Int =
        try {
            socket.apply { soTimeout = millis(timeout) }.getInputStream().read(into, offset, length)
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

    private fun written(bytes: ByteArray): Boolean {
        try {
            socket.getOutputStream().write(bytes)
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // Reset or closed: the client is gone.
            return false
        }
        return true
    }
}

/**
 * Runs the blocking [call] on [io]. A blocking socket call cannot be interrupted, so a cancelled
 * wait runs [onCancel], which closes the socket and so ends the call, and rethrows.
 */
@Suppress("SuspendFunSwallowedCancellation") // Rethrown: it only closes the socket first.
private suspend fun <T> blocking(
    io: CoroutineDispatcher,
    onCancel: () -> Unit,
    call: () -> T,
): T =
    coroutineScope {
        val running = async(io) { call() }
        try {
            running.await()
        } catch (cancelled: CancellationException) {
            onCancel()
            throw cancelled
        }
    }

/** [timeout] as a socket timeout: whole milliseconds, at least 1 (0 would mean no timeout). */
private fun millis(timeout: Duration): Int = timeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

private const val END = -1

/**
 * The listen backlog hinted to the system, for connections not accepted yet: while every slot is
 * taken the server stops accepting, and the system may still queue them.
 */
private const val BACKLOG = 8

private val LOOPBACK_BYTES = byteArrayOf(127, 0, 0, 1)
