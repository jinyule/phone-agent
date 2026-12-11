package dev.phoneagent.app.server

import android.os.Looper
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskSession
import dev.phoneagent.app.task.TrackedTask
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.protocol.ClientLaunch
import dev.phoneagent.core.protocol.ClientLauncher
import dev.phoneagent.core.protocol.JsonRpcId
import dev.phoneagent.core.protocol.McpOutcome
import dev.phoneagent.core.protocol.McpVersion
import dev.phoneagent.core.protocol.http.TokenDigest
import dev.phoneagent.core.protocol.http.ToolServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A well-formed token of low entropy (no secret scanner mistakes it for one). */
internal val TOKEN = "test-token" + "A".repeat(TokenDigest.TOKEN_LENGTH - "test-token".length)

/** Another such token, never paired with [TOKEN]. */
internal val OTHER = "test-other" + "B".repeat(TokenDigest.TOKEN_LENGTH - "test-other".length)

/** The digest the store keeps for [token], worked out apart from the app's code. */
internal fun digestOf(token: String): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.US_ASCII))
        .joinToString("") { "%02x".format(Locale.ROOT, it) }

/** A port free on 127.0.0.1 a moment ago. */
internal fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

/** Runs the main looper until [condition] holds, for at most ten seconds; whether it holds then. */
internal fun waitUntil(condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + DEADLINE_NS
    while (!condition() && System.nanoTime() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(POLL_MS)
    }
    return condition()
}

/** Runs the main looper until [condition] holds, for at most ten seconds; fails with [what] after that. */
internal fun awaitUntil(
    what: String,
    condition: () -> Boolean,
) {
    assertTrue(what, waitUntil(condition))
}

/**
 * Where a test runs [hub]'s [ToolServerHub.serve]: on [thread], one of its own unless the hub's main
 * work is to share it, shut down by [close] (or [settle]) once the hub has closed its server. The
 * server's connections run elsewhere (the hub's IO).
 */
internal class Serving(
    private val hub: ToolServerHub,
    private val thread: ExecutorService = Executors.newSingleThreadExecutor(),
) {
    private val threads = thread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + threads)

    /** Serves until cancelled, or until [close]. */
    fun start(): Job = scope.launch { hub.serve() }

    /**
     * Keeps the serving thread busy until the returned handle is closed: the hub takes up nothing
     * saved meanwhile, while its server goes on answering.
     */
    fun hold(): AutoCloseable {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        thread.execute {
            entered.countDown()
            gate.await()
        }
        assertTrue("the serving thread is held", entered.await(HOLD_S, TimeUnit.SECONDS))
        return AutoCloseable { gate.countDown() }
    }

    /**
     * Returns once the serving thread has run [turns] tasks put to it one after another, so work it
     * had queued, and the work each of those queued in turn, up to [turns] deep, has run.
     */
    fun drain(turns: Int) {
        repeat(turns) { thread.submit {}.get(HOLD_S, TimeUnit.SECONDS) }
    }

    /**
     * Cancels every serve started here and waits up to [timeoutMs] for them all to end, the serving
     * thread still running meanwhile; then shuts the thread down, also when they did not end, and
     * fails if they did not.
     */
    fun settle(timeoutMs: Long) {
        try {
            scope.cancel()
            val ended = runBlocking { withTimeoutOrNull(timeoutMs) { scope.coroutineContext.job.join() } }
            if (ended == null) throw AssertionError("the serves did not end within $timeoutMs ms")
        } finally {
            threads.close()
        }
    }

    /** Stops serving and waits until the server is closed. */
    fun close() {
        scope.cancel()
        awaitUntil("the server closed") { !hub.serving }
        threads.close()
    }
}

/** A connection to 127.0.0.1:[port], made at once. */
internal fun connect(port: Int): Socket =
    Socket().apply {
        connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_MS)
        soTimeout = READ_MS
    }

/** The status of a ping with [bearer] on 127.0.0.1:[port], or `null` when nothing listens there. */
internal fun status(
    bearer: String,
    port: Int,
): Int? {
    val body = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
    val request =
        "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $bearer\r\n" +
            "Content-Type: application/json\r\nMCP-Protocol-Version: 2025-11-25\r\n" +
            "Content-Length: ${body.length}\r\n\r\n$body"
    return try {
        connect(port).use { socket ->
            socket.getOutputStream().write(request.toByteArray())
            statusOf(socket)
        }
    } catch (ignoredRefused: IOException) {
        // Nothing listens: the connection is refused.
        null
    }
}

/** The status in the first line [socket] reads, `null` when it is closed first. */
internal fun statusOf(socket: Socket): Int? =
    socket
        .getInputStream()
        .bufferedReader()
        .readLine()
        ?.split(" ")
        ?.getOrNull(1)
        ?.toInt()

/** Whether the server closed [socket] (it reads its end, or a reset) within [READ_MS]. */
internal fun closedByServer(socket: Socket): Boolean =
    try {
        socket.getInputStream().read() == -1
    } catch (reset: SocketException) {
        // A connection closed with data unread is reset.
        reset.message.orEmpty().contains("reset", ignoreCase = true)
    }

/**
 * A task slot that a computer's tool task takes only when [claims] says, and that records what it
 * is served and the tasks the computer asks for; those get [start], and [find] gives [tracked] for
 * its id.
 */
internal class RecordingSlot : SharedTaskSlot {
    @Volatile
    var served: ExternalTasks? = null

    /** How many times the slot was served a server's tasks (not `null`). */
    val servings = AtomicInteger()

    /** Whether a computer's task takes the slot when it asks. */
    @Volatile
    var claims: Boolean = false

    @Volatile
    var start: RunStart = RunStart.Busy

    @Volatile
    var tracked: TrackedTask? = null

    /** The tasks the computer asked for, each command with its options. */
    val runs: MutableList<Pair<String, TaskOptions>> = CopyOnWriteArrayList()

    override suspend fun claimForClient(
        task: TaskId,
        shown: TaskSession,
    ): Boolean = claims

    override fun serve(tasks: ExternalTasks?): Job? {
        served = tasks
        if (tasks != null) servings.incrementAndGet()
        return null
    }

    override suspend fun run(
        command: String,
        options: TaskOptions,
    ): RunStart {
        runs += command to options
        return start
    }

    override fun find(id: TaskId): TrackedTask? = tracked?.takeIf { it.id == id }
}

private const val DEADLINE_NS = 10_000_000_000L
private const val POLL_MS = 10L
private const val CONNECT_MS = 2_000
private const val READ_MS = 5_000
private const val HOLD_S = 10L

/** The port a [FakeParts] server says it listens on: the settings' default. */
internal val FAKE_PORT = ToolServerSettings().port

/**
 * Server parts that bind no socket: each start is counted and says it listens on [FAKE_PORT]. The
 * computer's tasks open with what [launcherOf] makes of the app's launcher.
 */
internal open class FakeParts(
    private val launcherOf: (AppClientLauncher) -> ClientLauncher = { it },
) : ServerParts() {
    @Volatile
    var starts = 0

    override fun launcher(launcher: AppClientLauncher): ClientLauncher = launcherOf(launcher)

    override fun listen(
        server: ToolServer,
        scope: CoroutineScope,
    ): InetSocketAddress {
        starts++
        return InetSocketAddress(InetAddress.getLoopbackAddress(), FAKE_PORT)
    }

    override fun close(server: ToolServer) = Unit
}

/** The closing's lock as a test sees it: the timeouts it was held for, and whether it is. */
internal class RecordedAwake : KeepAwake {
    val holds = mutableListOf<Long>()
    var held = false

    override fun hold(timeoutMs: Long) {
        holds += timeoutMs
        held = true
    }

    override fun release() {
        held = false
    }
}

/** This launcher, each task it builds changed by [change]; what is given back goes to it. */
internal fun AppClientLauncher.changed(change: (ClientLaunch) -> ClientLaunch): ClientLauncher {
    val app = this
    return object : ClientLauncher {
        override suspend fun launch(model: ChatModel): ClientLaunch? = app.launch(model)?.let(change)

        override fun withdraw(launch: ClientLaunch) = app.withdraw(launch)
    }
}

/** A modern `tools/call` of `phone_observe` as request [id]. */
internal fun observeCall(id: Long = 1): McpOutcome.Call =
    McpOutcome.Call(
        JsonRpcId.Numeric(id),
        McpVersion.V2026_07_28,
        "phone_observe",
        buildJsonObject { put("reason", "test-observe") },
        null,
        null,
    )
