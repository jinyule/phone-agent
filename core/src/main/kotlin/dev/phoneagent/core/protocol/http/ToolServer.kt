package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.ClientCall
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.protocol.McpOutcome
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskCalls
import dev.phoneagent.core.protocol.TaskTools
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
 * With [phoneTasks], the same `/mcp` serves the task-level tools too: calls of [TaskTools] are
 * answered from the phone's tasks ([TaskCalls], in the scope the server was started in), never
 * queued in [tasks]; every other call is. Constructing one fails ([IllegalArgumentException])
 * unless the dispatcher lists the task-level tools exactly when [phoneTasks] is given: after every
 * other tool, as [TaskTools.listed] gives them for the settings of [tasks].
 *
 * At most [ToolServerConfig.maxConnections] connections are served at once; up to
 * [ToolServerConfig.maxTurnedAway] more are answered 503 with `Retry-After` and closed, and any
 * past those are closed at once, unanswered: a flood of connections costs no more than that. Each
 * one turned away or closed unanswered is told to [ToolServerEvents] first.
 * Constructing one fails ([IllegalArgumentException]) unless
 * that is at least the tasks' queue limit + 2, so a full queue is answered as such, not with 503.
 * [close] stops listening and drops every connection, also one accepted as it closes; the calls
 * they streamed count as given up. [awaitClosed] returns once all of that is done.
 * Closing [tasks] is the owner's. A connection that fails otherwise than by I/O (a bug, or a
 * launcher that throws more than `IOException`) fails alone, to the exception handler of the
 * scope it was started in. An accept that fails while the socket is still open (a full descriptor
 * table, say) is told to [ToolServerEvents.acceptFailed] and waited out, from [ACCEPT_PAUSE_MS]
 * doubling up to [ACCEPT_PAUSE_MAX_MS]; only [close] ends accepting.
 *
 * The blocking socket calls, accepting included, run on the server's own view of
 * [Dispatchers.IO], at most [ToolServerConfig.threads] at once: the server never takes the rest of
 * the app's IO threads, and the app's IO work never keeps the server from accepting.
 */
public class ToolServer internal constructor(
    config: ToolServerConfig,
    tokens: TokenVerifier,
    dispatcher: McpDispatcher,
    private val tasks: ClientTasks,
    private val host: Host,
    private val phoneTasks: PhoneTasks? = null,
) {
    /**
     * @param time the clock of the deadlines and the authentication limit (tests pass their own).
     * @param events told of the connections not served and the accepts that failed.
     * @param phoneTasks the phone's tasks the task-level tools reach; `null` without those tools.
     */
    @Suppress("LongParameterList") // Past the four parts every server needs, each has a default.
    public constructor(
        config: ToolServerConfig,
        tokens: TokenVerifier,
        dispatcher: McpDispatcher,
        tasks: ClientTasks,
        time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        events: ToolServerEvents = ToolServerEvents(),
        phoneTasks: PhoneTasks? = null,
    ) : this(config, tokens, dispatcher, tasks, serverHost(config, time, events), phoneTasks)

    /**
     * What the server runs on: [time], the [io] its blocking socket calls run on, who is told of
     * the connections not served and the accepts that failed ([events]), and how its socket is
     * [bind]ed (tests pass their own).
     */
    internal class Host(
        val time: TimeSource.WithComparableMarks,
        val io: CoroutineDispatcher,
        val events: ToolServerEvents,
        val bind: (port: Int) -> ServerSocket,
    )

    private val serving =
        Serving(
            config,
            Gate(config, tokens, AuthLimiter(host.time)),
            dispatcher,
            ::submit,
            tasks.texts,
            host.time,
        )
    private val io = host.io

    init {
        val needed = tasks.queueLimit + STREAMS_BESIDE_THE_QUEUE
        require(config.maxConnections >= needed) {
            "maxConnections must be at least queueLimit + $STREAMS_BESIDE_THE_QUEUE ($needed): a stream for each " +
                "queued call, one for the running call and one for a notification; got ${config.maxConnections}"
        }
        val listed = dispatcher.tools
        val taskTools = if (phoneTasks == null) emptyList() else TaskTools.listed(tasks.config)
        val others = listed.dropLast(taskTools.size)
        require(listed.takeLast(taskTools.size) == taskTools && others.none { it.def.name in TaskTools.names }) {
            "the dispatcher must list the task-level tools last, as TaskTools.listed gives them for the tasks' " +
                "config, exactly when phoneTasks is given"
        }
    }

    /** Answers the task-level calls once started: in the scope the server listens in. */
    @Volatile
    private var taskCalls: TaskCalls? = null

    private val slots = Semaphore(config.maxConnections)
    private val turning = Semaphore(config.maxTurnedAway)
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
        val socket = host.bind(port)
        val started =
            Listening(
                socket,
                CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job)),
            )
        listening = started
        taskCalls = phoneTasks?.let { TaskCalls(it, tasks, started.scope) }
        // On the server's IO: a socket accepted as the server closes is handed over without a
        // dispatch to another thread, which a cancelled scope would never make.
        started.scope.launch(io) { accept(started) }
        return socket.localSocketAddress as InetSocketAddress
    }

    /**
     * Stops listening and drops every connection, also when closing the socket fails. An
     * [IOException] from the socket is not thrown; anything else is thrown after the connections
     * are dropped. Nothing when not started.
     */
    @Synchronized
    public fun close() {
        listening?.let {
            try {
                it.socket.close()
            } catch (
                @Suppress("SwallowedException") failed: IOException,
            ) {
                // Nothing more to do with the socket; its connections are dropped all the same.
            } finally {
                it.scope.cancel()
            }
        }
    }

    /**
     * Returns once the server, closed, has stopped accepting and every connection has ended, each
     * having given its call up first. At once when never started; waits for [close] until then.
     */
    public suspend fun awaitClosed() {
        val started = synchronized(this) { listening } ?: return
        started.scope.coroutineContext.job
            .join()
    }

    private suspend fun accept(listening: Listening) {
        // Also stops once the scope is cancelled without a close: no blocking accept after that.
        while (currentCoroutineContext().isActive) {
            val client = next(listening.socket) ?: break
            when {
                slots.tryAcquire() -> {
                    owned(listening, slots, client) { serve() }
                }

                turning.tryAcquire() -> {
                    host.events.turnedAway()
                    owned(listening, turning, client) { turnAway() }
                }

                else -> {
                    host.events.dropped()
                    dropped(client)
                }
            }
        }
    }

    /** [call] answered from the phone's tasks when it is a task-level call, else queued in [tasks]. */
    private suspend fun submit(call: McpOutcome.Call): ClientCall {
        val taskCalls = taskCalls
        return if (taskCalls != null && call.tool in TaskTools.names) taskCalls.submit(call) else tasks.submit(call)
    }

    private fun connected(client: Socket): McpConnection = McpConnection(SocketConnection(client, io), serving)

    /**
     * Has [client] served as [served] says in [listening]'s scope, holding a permit of [permits],
     * and closed in the end: also when the server closed before its connection could start.
     */
    private fun owned(
        listening: Listening,
        permits: Semaphore,
        client: Socket,
        served: suspend McpConnection.() -> Unit,
    ) {
        listening.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                holding(permits) { connected(client).served() }
            } finally {
                dropped(client)
            }
        }
    }

    /** Runs [block], then gives back the permit of [permits] it was started with. */
    private suspend fun holding(
        permits: Semaphore,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } finally {
            permits.release()
        }
    }

    /** Closes [client]: unanswered past the connections served and turned away, else once it is done. */
    private fun dropped(client: Socket) {
        try {
            client.close()
        } catch (
            @Suppress("SwallowedException") gone: IOException,
        ) {
            // Closing failed: the socket is gone either way.
        }
    }

    /** The next connection; `null` once the socket closed. Other failures are told and waited out. */
    private suspend fun next(socket: ServerSocket): Socket? {
        var pause = ACCEPT_PAUSE_MS
        while (true) {
            try {
                // A socket accepted as the server closes is still handed over, to be closed by its owner.
                return withContext(io + NonCancellable) { socket.accept() }
            } catch (
                @Suppress("SwallowedException") failed: IOException,
            ) {
                // close() closed the socket: no more connections. Else (EMFILE, say) it may pass.
                if (socket.isClosed) return null
                host.events.acceptFailed(failed::class.java.name)
            }
            delay(pause)
            pause = minOf(pause * 2, ACCEPT_PAUSE_MAX_MS)
        }
    }

    private class Listening(
        val socket: ServerSocket,
        val scope: CoroutineScope,
    )
}

/** The running call's stream and one for a notification (a legacy cancellation, say). */
private const val STREAMS_BESIDE_THE_QUEUE = 2

/** The first wait after an accept failed while the socket stayed open. */
internal const val ACCEPT_PAUSE_MS: Long = 50

/** The longest such wait: each failure in a row doubles it up to this. */
internal const val ACCEPT_PAUSE_MAX_MS: Long = 1_000

/**
 * The [ToolServer.Host] the public constructor gives a server: [time], its own view of [io] that runs
 * at most [ToolServerConfig.threads] of the blocking socket calls at once, [events], and [bind]
 * to make its listening socket. Tests build theirs here as well and pass only a [bind] of their own.
 */
internal fun serverHost(
    config: ToolServerConfig,
    time: TimeSource.WithComparableMarks,
    events: ToolServerEvents,
    bind: (port: Int) -> ServerSocket = ::loopback,
    io: CoroutineDispatcher = Dispatchers.IO,
): ToolServer.Host = ToolServer.Host(time, io.limitedParallelism(config.threads), events, bind)

private fun loopback(port: Int): ServerSocket = ServerSocket(port, BACKLOG, LOOPBACK)

private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
private const val BACKLOG = 16
