package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.McpDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.time.TimeSource

/**
 * The MCP server over Streamable HTTP (design §5, ADR 2026-11-13-toolserver): `POST /mcp` on
 * 127.0.0.1 only, every request checked by [Gate] before its body is read, `tools/call`s run as the
 * steps of the computer's task in [tasks]. Hand-written HTTP/1.1 ([McpConnection]): no new
 * dependency, and every limit and deadline is ours (D15).
 *
 * At most [ToolServerConfig.maxConnections] connections are served at once; one more is answered
 * 503 with `Retry-After` and closed. [close] stops listening and drops every connection; the
 * calls they streamed count as given up. Closing [tasks] is the owner's. A connection that fails
 * otherwise than by I/O (a bug, or a launcher that throws more than `IOException`) fails alone, to
 * the exception handler of the scope it was started in.
 *
 * @param time the clock of the deadlines and the authentication limit (tests pass their own).
 * @param io where the blocking socket calls run: one thread per connection blocks in a read.
 */
public class ToolServer(
    config: ToolServerConfig,
    tokens: TokenVerifier,
    dispatcher: McpDispatcher,
    tasks: ClientTasks,
    time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val serving =
        Serving(config, Gate(config, tokens, AuthLimiter(time)), dispatcher, tasks::submit, tasks.texts, time)
    private val slots = Semaphore(config.maxConnections)
    private val port = config.port
    private var listening: Listening? = null

    /**
     * Listens on 127.0.0.1 at the configured port and serves in [scope] until [close]. Returns the
     * address bound. Throws the [IOException] binding failed with (the port is taken): the caller
     * shows why, the server does not move to another port. Starts once.
     */
    @Synchronized
    public fun start(scope: CoroutineScope): InetSocketAddress {
        check(listening == null) { "a ToolServer starts once" }
        val socket = ServerSocket(port, BACKLOG, LOOPBACK)
        val started =
            Listening(
                socket,
                CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job)),
            )
        listening = started
        started.scope.launch { accept(started) }
        return socket.localSocketAddress as InetSocketAddress
    }

    /** Stops listening and drops every connection. Nothing when not started. */
    @Synchronized
    public fun close() {
        listening?.let {
            it.socket.close()
            it.scope.cancel()
        }
    }

    private suspend fun accept(listening: Listening) {
        while (true) {
            val client = next(listening.socket) ?: break
            val connection = McpConnection(SocketConnection(client, io), serving)
            listening.scope.launch {
                if (slots.tryAcquire()) {
                    try {
                        connection.serve()
                    } finally {
                        slots.release()
                    }
                } else {
                    connection.turnAway()
                }
            }
        }
    }

    /** The next connection; `null` once the socket closed. */
    private suspend fun next(socket: ServerSocket): Socket? =
        try {
            withContext(io) { socket.accept() }
        } catch (
            @Suppress("SwallowedException") closed: IOException,
        ) {
            // close() closed the socket: no more connections.
            null
        }

    private class Listening(
        val socket: ServerSocket,
        val scope: CoroutineScope,
    )
}

private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
private const val BACKLOG = 16
