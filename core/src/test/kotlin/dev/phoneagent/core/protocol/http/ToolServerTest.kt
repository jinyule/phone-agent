package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.agent.LoopTexts
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.ClientRig
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.PromptWithdrawn
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolGroup
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import dev.phoneagent.core.policy.rules.Refusal as PolicyRefusal

/**
 * The server on a real loopback socket, over the loop assembled as the app assembles it (WP05
 * rules, the phase-1 tools the computer is given, a scripted screen), in real time (design §9 B).
 */
@Suppress("InjectDispatcher") // Real sockets: the loop and the clients need real threads.
class ToolServerTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val servers = mutableListOf<ToolServer>()

    /** The sockets [serve] bound, closed after each test whether or not a server took them. */
    private val sockets = mutableListOf<ServerSocket>()
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val tools =
        PhaseOneTools
            .create(ScreenComponents(lexicon = rules.lexicon, vision = false).presenter)
            .filter { it.group == ToolGroup.PHONE || it.def.name == "hand_to_user" }

    private val bank: ScreenSnapshot =
        Screens
            .snapshot(
                "s20",
                listOf(
                    el("e1", ElementRole.BUTTON, "返回", box(0, 30, 80, 90), setOf(ElementState.CLICKABLE)),
                    el("e2", ElementRole.TEXT, "MARK_ELEMENT 余额 12,345.67", box(40, 200, 700, 260)),
                ),
            ).copy(pkg = "com.icbc", activity = "com.icbc.MARK_ACTIVITY")

    @AfterEach
    fun stop() {
        servers.forEach(ToolServer::close)
        sockets.forEach(ServerSocket::close)
        scope.cancel()
    }

    private class Running(
        val rig: HttpRig,
        val port: Int,
        val address: InetSocketAddress,
    )

    /** A port that was free a moment ago. Only the test of the server's own binding uses one. */
    private fun freePort(): Int = ServerSocket(0, 1, loopback).use { it.localPort }

    /**
     * Starts a server that binds its configured port itself, as the app's does, on a port [freePort]
     * found; returns that port and the address the server bound. The port is free only until it is let
     * go, so another process may take it in between: that failure alone, a [BindException] from binding
     * the port, starts another server on another port, [tries] times in all. The last try's failure is
     * thrown as it is, and so is any other failure at once.
     */
    private fun startOwnBinding(
        rig: HttpRig,
        tries: Int = OWN_BINDING_TRIES,
    ): Pair<Int, InetSocketAddress> {
        val port = freePort()
        val server = ToolServer(ToolServerConfig(port = port), rig.tokens, rig.dispatcher, rig.client.tasks)
        servers += server
        return try {
            port to server.start(scope)
        } catch (taken: BindException) {
            // The port may have been taken after freePort let it go: another port, unless this was the last try.
            if (tries == 1) throw taken
            startOwnBinding(rig, tries - 1)
        }
    }

    /**
     * A server on a port the system picks. Its socket is bound here and stays open until [build]'s
     * server takes it through the bind it is given, so nothing else can take the port in between, as
     * it could a port found free and let go. The port goes into the config: the server checks `Host`
     * and `Origin` against it.
     */
    private fun serve(
        screen: ScriptedScreen = ScriptedScreen(Screens.CHAT),
        unattended: Boolean = false,
        queueLimit: Int = ClientConfig.DEFAULT_QUEUE_LIMIT,
        config: (Int) -> ToolServerConfig = { ToolServerConfig(port = it) },
        build: (HttpRig, bind: (port: Int) -> ServerSocket) -> ToolServer = HttpRig::server,
    ): Running {
        val socket = ServerSocket(0, BACKLOG, loopback).also { sockets += it }
        val port = socket.localPort
        val client =
            ClientRig(
                scope,
                tools,
                policy = rules.engine,
                intents = rules.resolver,
                screen = screen,
                config = ClientConfig(vision = false, queueLimit = queueLimit),
                settings = TaskStarted(SecurityLevel.STANDARD, unattended = unattended),
            )
        val rig = HttpRig(scope, client, config(port))
        val server = build(rig) { asked -> socket.also { check(asked == port) { "bind $asked, held $port" } } }
        servers += server
        return Running(rig, port, server.start(scope))
    }

    /**
     * A client connection: what it sends (the requests of [Http] name the default port in `Host`;
     * this one's is put instead), and what it reads.
     */
    private inner class Raw(
        private val port: Int,
    ) : AutoCloseable {
        val socket = Socket(loopback, port).apply { soTimeout = 20_000 }

        /** Past this, reading fails the test: a stream that never ends, keep-alives and all. */
        private val until = System.nanoTime() + CONNECTION_LIMIT.inWholeNanoseconds

        fun send(text: String) =
            socket.getOutputStream().write(
                text.replace("Host: 127.0.0.1:${Http.PORT}", "Host: 127.0.0.1:$port").toByteArray(),
            )

        /** Reads one answer with a body length; each read waits at most the socket timeout. */
        fun answer(): Http.Answer {
            val input = socket.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                check(System.nanoTime() < until) { "no whole head within $CONNECTION_LIMIT" }
                val byte = input.read()
                check(byte >= 0) { "the server closed the connection inside a head" }
                head.append(byte.toChar())
            }
            val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
            return Http.answers(head.toString() + input.readNBytes(length).decodeToString()).single()
        }

        /** Reads an event stream's head: the stream started, so its call is queued. */
        fun streamHead(): String {
            val input = socket.getInputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                check(System.nanoTime() < until) { "no whole head within $CONNECTION_LIMIT" }
                val byte = input.read()
                check(byte >= 0) { "the server closed the connection inside a head" }
                head.append(byte.toChar())
            }
            return head.toString()
        }

        /** Reads until the server closes the connection. */
        fun rest(): String {
            val input = socket.getInputStream()
            val read = ByteArrayOutputStream()
            val chunk = ByteArray(CHUNK)
            var n = 0
            while (n >= 0) {
                check(System.nanoTime() < until) { "the server kept the connection open past $CONNECTION_LIMIT" }
                n = input.read(chunk)
                if (n > 0) read.write(chunk, 0, n)
            }
            return read.toString(Charsets.UTF_8)
        }

        override fun close() = socket.close()
    }

    /**
     * [request] on a new connection, read until the server closes it; with [done] the client says
     * it sent all (a refused request is then closed without lingering).
     */
    private fun exchange(
        port: Int,
        request: String,
        done: Boolean = false,
    ): List<Http.Answer> =
        Raw(port).use {
            it.send(request)
            if (done) it.socket.shutdownOutput()
            Http.answers(it.rest())
        }

    private fun Http.Answer.result(): JsonObject = events().single().getValue("result").jsonObject

    private fun JsonObject.text(): String =
        getValue("content").jsonArray.joinToString("\n") {
            it.jsonObject
                .getValue("text")
                .jsonPrimitive.content
        }

    private fun JsonObject.isError(): Boolean = getValue("isError").jsonPrimitive.content == "true"

    /**
     * Waits up to 10 s for [check] to hold, then asserts the result of its last run; [check] is not
     * run again once it holds.
     */
    private suspend fun eventually(
        what: String,
        check: suspend () -> Boolean,
    ) {
        val held =
            withTimeoutOrNull(10.seconds) {
                while (!check()) delay(20)
                true
            }
        assertTrue(held == true, what)
    }

    private fun tap(
        ref: String,
        id: Int,
        screen: String = "s12",
    ) = Http.call("phone_tap", """{"screen":"$screen","ref":"$ref","reason":"点 $ref"}""", id)

    private suspend fun Running.asked(): ApprovalAsked? =
        rig.client
            .events()
            .filterIsInstance<ApprovalAsked>()
            .singleOrNull()

    private suspend fun Running.status(call: String): ToolStatus? =
        rig.client
            .events()
            .filterIsInstance<ToolResultRecorded>()
            .singleOrNull { it.callId.value == call }
            ?.result
            ?.status

    /** A connection whose `tools/list` is answered 200, kept open: it holds a slot. */
    private fun held(port: Int): Raw {
        val until = System.nanoTime() + 10_000_000_000
        while (true) {
            val raw = Raw(port)
            raw.send(Http.list())
            if (raw.answer().status == 200) return raw
            raw.close()
            check(System.nanoTime() < until) { "no free slot within 10 s" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `it listens on 127·0·0·1 at its port, once, and a taken port fails loudly`() {
        val running = serve()
        assertEquals(InetSocketAddress(loopback, running.port), running.address)
        assertThrows<IllegalStateException> { servers.single().start(scope) }
        val again = running.rig.server()
        assertThrows<IOException> { again.start(scope) }
        again.close()
        running.rig.server().close()
    }

    @Test
    fun `by default it binds 127·0·0·1 at its configured port itself`() {
        val (port, bound) = startOwnBinding(serve().rig)
        assertEquals(InetSocketAddress(loopback, port), bound)
        assertEquals(200, exchange(port, Http.list(extra = listOf("Connection" to "close"))).single().status)
    }

    @Test
    fun `observe, then tap, each answer what the loop recorded`() =
        runBlocking {
            val screen = ScriptedScreen(Screens.CHAT)
            val running = serve(screen)
            val observed = exchange(running.port, Http.call("phone_observe", """{"reason":"看"}""")).single().result()
            assertFalse(observed.isError())
            assertTrue("s12" in observed.text(), observed.text())

            val tapped = exchange(running.port, tap("e1", 2)).single().result()
            assertFalse(tapped.isError(), tapped.text())
            assertEquals(1, screen.actions.size)
            assertEquals(1, running.rig.client.launches.size, "one task")
        }

    @Test
    fun `a tap that lands in a bank app answers its withheld header only`() =
        runBlocking {
            val screen = ScriptedScreen(Screens.CHAT)
            screen.answers(ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.CHANGED, bank))
            val running = serve(screen)
            exchange(running.port, Http.call("phone_observe", """{"reason":"看"}"""))
            val tapped = exchange(running.port, tap("e1", 2)).single()
            assertFalse("MARK" in tapped.body, tapped.body)
            assertTrue(LoopTexts().screenWithheld in tapped.result().text(), tapped.body)
        }

    @Test
    fun `a send waits for the user on the phone, and runs once approved`() =
        runBlocking {
            val running = serve()
            exchange(running.port, Http.call("phone_observe", """{"reason":"看"}"""))
            val answer = async(Dispatchers.IO) { exchange(running.port, tap("e10", 2)) }
            var asked: ApprovalAsked? = null
            eventually("the card is shown") {
                asked =
                    running.rig.client
                        .events()
                        .filterIsInstance<ApprovalAsked>()
                        .singleOrNull()
                asked != null
            }
            assertTrue(
                running.rig.client.tasks.latest.value!!
                    .answer(asked!!.promptId, UserReply.Approve),
            )
            val sent = answer.await().single().result()
            assertFalse(sent.isError(), sent.text())
        }

    @Test
    fun `unattended, a send is refused at once`() =
        runBlocking {
            val running = serve(unattended = true)
            exchange(running.port, Http.call("phone_observe", """{"reason":"看"}"""))
            val refused = exchange(running.port, tap("e10", 2)).single().result()
            assertTrue(refused.isError())
            assertEquals(LoopTexts().confirmUnavailable, refused.text())
        }

    @Test
    fun `a client that leaves while a send waits gives it up, and the next tap must look first`() =
        runBlocking {
            val screen = ScriptedScreen(Screens.CHAT)
            val running = serve(screen)
            exchange(running.port, Http.call("phone_observe", """{"reason":"看"}"""))
            val leaving = Raw(running.port)
            leaving.send(tap("e10", 2))
            eventually("the card is shown") {
                running.rig.client
                    .events()
                    .any { it is ApprovalAsked }
            }
            leaving.close()
            eventually("the card is withdrawn") {
                running.rig.client
                    .events()
                    .any { it is PromptWithdrawn }
            }
            eventually("the call is cancelled") {
                running.rig.client
                    .resultRecord("mcp-2")
                    .result.status == ToolStatus.CANCELLED
            }

            val next = exchange(running.port, tap("e1", 3)).single().result()
            assertTrue(next.isError())
            val verdicts =
                running.rig.client
                    .events()
                    .filterIsInstance<PolicyVerdictRecorded>()
            assertEquals(PolicyRefusal.NO_SCREEN.reason, (verdicts.last().verdict as Verdict.Refuse).reason)
            assertEquals(PolicyRefusal.NO_SCREEN.hint, next.text())
            assertTrue(screen.actions.isEmpty(), "nothing was tapped")
            assertFalse(running.rig.client.tasks.paused.value)
        }

    @Test
    fun `closing the server gives up a call waiting on the phone, so its card takes no approval`() =
        runBlocking {
            val screen = ScriptedScreen(Screens.CHAT)
            val running = serve(screen)
            exchange(running.port, Http.call("phone_observe", """{"reason":"看"}"""))
            Raw(running.port).use { waiting ->
                waiting.send(tap("e10", 2))
                eventually("the card is shown") { running.asked() != null }
                val asked = running.asked()!!
                servers.single().close()
                eventually("the call is cancelled") { running.status("mcp-2") == ToolStatus.CANCELLED }
                val events = running.rig.client.events()
                assertEquals(1, events.count { it is PromptWithdrawn }, "the card is withdrawn")
                val run = running.rig.client.tasks.latest.value!!
                assertFalse(run.answer(asked.promptId, UserReply.Approve), "the old card takes no approval")
                assertTrue(screen.actions.isEmpty(), "nothing was sent")
            }
        }

    @Test
    fun `a queued call a legacy client cancels ends its stream unanswered at once, freeing its slot`() =
        runBlocking {
            val screen = ScriptedScreen(Screens.CHAT)
            val running =
                serve(screen, queueLimit = 1, config = { ToolServerConfig(port = it, maxConnections = 3) })
            val port = running.port
            exchange(port, Http.call("phone_observe", """{"reason":"看"}"""))
            Raw(port).use { waiting ->
                waiting.send(tap("e10", 2))
                eventually("the card is shown") { running.asked() != null }
                Raw(port).use { queued ->
                    val params = """{"name":"phone_observe","arguments":{"reason":"再看"}}"""
                    queued.send(Http.legacy("""{"jsonrpc":"2.0","id":22,"method":"tools/call","params":$params}"""))
                    assertTrue(" 200 " in queued.streamHead())
                    val cancel = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":22}}"""
                    assertEquals(202, exchange(port, Http.legacy(cancel), done = true).single().status)
                    val started = System.nanoTime()
                    val rest = queued.rest()
                    val tookMs = (System.nanoTime() - started) / 1_000_000
                    assertEquals("", rest, "no answer, no keep-alive")
                    assertTrue(tookMs < 5_000, "$tookMs ms")
                    // Its slot is free while the client still holds the socket: the send and two more fit.
                    val closing = Http.list(extra = listOf("Connection" to "close"))
                    held(port).use { eventually { exchange(port, closing).single().status == 200 } }
                }
                val run = running.rig.client.tasks.latest.value!!
                assertTrue(run.answer(running.asked()!!.promptId, UserReply.Approve))
                assertFalse(
                    Http
                        .answers(waiting.rest())
                        .single()
                        .result()
                        .isError(),
                )
            }
            assertEquals(1, screen.actions.size, "the send")
            assertEquals(null, running.status("mcp-3"), "the call given up never ran")
        }

    @Test
    fun `by default a full queue is answered as such, not with 503`() =
        runBlocking {
            val running = serve()
            val port = running.port
            exchange(port, Http.call("phone_observe", """{"reason":"看"}"""))
            val streams = mutableListOf<Raw>()
            try {
                val waiting = Raw(port).also { streams += it }
                waiting.send(tap("e10", 2))
                eventually("the card is shown") { running.asked() != null }
                repeat(ClientConfig.DEFAULT_QUEUE_LIMIT) { n ->
                    val queued = Raw(port).also { streams += it }
                    queued.send(Http.call("phone_observe", """{"reason":"再看"}""", id = 3 + n))
                    assertTrue(" 200 " in queued.streamHead(), "queued")
                }
                val full = exchange(port, Http.call("phone_observe", """{"reason":"又看"}""", id = 9)).single()
                assertEquals(200, full.status, "call ${ClientConfig.DEFAULT_QUEUE_LIMIT + 2} is within the connections")
                assertEquals(ClientTexts().queueFull, full.result().text())
                assertTrue(full.result().isError())
            } finally {
                streams.forEach(Raw::close)
            }
        }

    @Test
    fun `a server whose connections cannot hold its queue, the running call and a notification fails to build`() {
        val rig = serve(queueLimit = 1, config = { ToolServerConfig(port = it, maxConnections = 3) }).rig
        val tight = ToolServerConfig(port = rig.config.port, maxConnections = 2)
        val failed =
            assertThrows<IllegalArgumentException> {
                ToolServer(tight, rig.tokens, rig.dispatcher, rig.client.tasks)
            }
        assertEquals(
            "maxConnections must be at least queueLimit + 2 (3): a stream for each queued call, " +
                "one for the running call and one for a notification; got 2",
            failed.message,
        )
    }

    @Test
    fun `the user stopping the task on the phone pauses the computer`() =
        runBlocking {
            val running = serve()
            exchange(running.port, Http.call("phone_observe", """{"reason":"看"}"""))
            val answer = async(Dispatchers.IO) { exchange(running.port, tap("e10", 2)) }
            eventually("the card is shown") {
                running.rig.client
                    .events()
                    .any { it is ApprovalAsked }
            }
            running.rig.client.tasks
                .pause()
            assertTrue(
                answer
                    .await()
                    .single()
                    .result()
                    .isError(),
            )
            eventually("paused") { running.rig.client.tasks.paused.value }
            val paused = exchange(running.port, tap("e1", 3)).single().result()
            assertEquals(ClientTexts().paused, paused.text())
        }

    @Test
    fun `a head sent a byte at a time is cut at its deadline`() =
        runBlocking {
            val running = serve(config = { ToolServerConfig(port = it, headerDeadlineMs = 1_000) })
            Raw(running.port).use { raw ->
                val writer =
                    launch(Dispatchers.IO) {
                        for (b in Http.list().replace("${Http.PORT}", "${running.port}").toByteArray()) {
                            raw.socket.getOutputStream().write(b.toInt())
                            delay(100)
                        }
                    }
                val started = System.nanoTime()
                val answer = raw.answer()
                val tookMs = (System.nanoTime() - started) / 1_000_000
                writer.cancelAndJoin()
                assertEquals(408, answer.status)
                assertTrue(tookMs in 900..5_000, "$tookMs ms")
            }
        }

    @Test
    fun `wrong hosts, origins, tokens, heads and bodies are refused`() {
        val running = serve()
        val port = running.port
        val noToken = Http.BASE.filterNot { it.first == "Authorization" }
        val cases =
            listOf(
                Http.post("{}", base = listOf("Host" to "evil.example:$port") + Http.BASE.drop(1)) to 403,
                Http.post("{}", listOf("Origin" to "http://evil.example")) to 403,
                Http.post("{}", base = noToken) to 401,
                Http.post("{}", base = noToken + ("Authorization" to "Bearer ${"B" + Http.TOKEN.drop(1)}")) to 401,
                Http.post("{}", listOf("X-Bad" to "a\u0001b")) to 400,
                Http.head(Http.BASE + ("Content-Length" to "${ToolServerConfig().maxBodyBytes + 1}")) + "{}" to 413,
                Http.head(Http.BASE + ("Transfer-Encoding" to "chunked")) + "2\r\n{}\r\n0\r\n\r\n" to 411,
            )
        for ((request, status) in cases) {
            val answer = exchange(port, request, done = true).single()
            assertEquals(status, answer.status, request.lines().first())
            assertEquals("close", answer.headers["connection"])
        }
    }

    @Test
    fun `accepts that fail while the socket is open are waited out, and the connection waiting is served`() {
        val failed = java.util.concurrent.CopyOnWriteArrayList<String>()
        val failing = mutableListOf<FailingAccepts>()
        val started = System.nanoTime()
        val running =
            serve(build = { rig, held ->
                val bind = { port: Int -> FailingAccepts(held(port), failures = 3).also { failing += it } }
                val host =
                    ToolServer.Host(
                        rig.time,
                        Dispatchers.IO,
                        ToolServerEvents(acceptFailed = { failed += it }),
                        bind,
                    )
                ToolServer(rig.config, rig.tokens, rig.dispatcher, rig.client.tasks, host)
            })
        assertEquals(200, exchange(running.port, Http.list(extra = listOf("Connection" to "close"))).single().status)
        val waited = (System.nanoTime() - started) / 1_000_000
        assertEquals(List(3) { "java.io.IOException" }, failed.toList(), "the class name only, never the message")
        assertTrue(waited >= ACCEPT_PAUSE_MS * (1 + 2 + 4), "each failure in a row waits twice as long: $waited ms")

        failing.single().close() // As close() does, though the server's scope goes on.
        Thread.sleep(ACCEPT_PAUSE_MAX_MS / 2)
        assertEquals(3, failed.size, "a closed socket ends accepting, it is no failure to wait out")
    }

    @Test
    fun `a connection past the limit is told to retry`() {
        val running = serve(queueLimit = 1, config = { ToolServerConfig(port = it, maxConnections = 3) })
        val held = List(3) { Raw(running.port) }
        try {
            for (raw in held) {
                raw.send(Http.list())
                assertEquals(200, raw.answer().status, "each holds a slot")
            }
            val busy = exchange(running.port, "", done = true).single()
            assertEquals(503, busy.status)
            assertEquals("1", busy.headers["retry-after"])
        } finally {
            held.forEach(Raw::close)
        }
        eventually { exchange(running.port, Http.list(extra = listOf("Connection" to "close"))).single().status == 200 }
    }

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `past the connections turned away, one more is closed unanswered, until a turned-away one is done`() {
        val config = { port: Int -> ToolServerConfig(port = port, maxConnections = 3, maxTurnedAway = 1) }
        val running = serve(queueLimit = 1, config = config)
        val held = List(3) { held(running.port) }
        try {
            Raw(running.port).use { turned ->
                assertTrue(turned.streamHead().startsWith("HTTP/1.1 503 "), "the one turned away is told to retry")
                val dropped = Raw(running.port).use { it.rest() }
                assertEquals("", dropped, "while it lingers, the next one is closed without a byte")
            }
            settles("one is turned away again") {
                Http.answers(Raw(running.port).use { it.rest() }).singleOrNull()?.status == 503
            }
        } finally {
            held.forEach(Raw::close)
        }
    }

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `the owner is told of each connection turned away and each closed unanswered, before the client sees it`() {
        val turnedAway = AtomicInteger()
        val dropped = AtomicInteger()
        val events =
            ToolServerEvents(turnedAway = { turnedAway.incrementAndGet() }, dropped = { dropped.incrementAndGet() })
        val config = { port: Int -> ToolServerConfig(port = port, maxConnections = 3, maxTurnedAway = 1) }
        val running = serve(queueLimit = 1, config = config, build = { rig, bind -> rig.server(bind, events) })
        val held = List(3) { held(running.port) }
        try {
            assertEquals(0 to 0, turnedAway.get() to dropped.get(), "the ones served are not counted")
            Raw(running.port).use { turned ->
                assertTrue(turned.streamHead().startsWith("HTTP/1.1 503 "), "turned away")
                assertEquals(1 to 0, turnedAway.get() to dropped.get())
                // While it lingers the next ones are closed unanswered; once it is done, turned away again.
                val seen = List(5) { Raw(running.port).use(Raw::rest) }
                assertTrue("" in seen, "some were closed unanswered: $seen")
                val answered = seen.filter { it.isNotEmpty() }
                assertTrue(answered.all { it.startsWith("HTTP/1.1 503 ") }, "$answered")
                assertEquals(1 + answered.size to seen.count { it.isEmpty() }, turnedAway.get() to dropped.get())
            }
        } finally {
            held.forEach(Raw::close)
        }
    }

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `a flood of connections leaves the app's IO threads free and takes no more threads than the server's bound`() {
        val config = { port: Int -> ToolServerConfig(port = port, maxConnections = 3, maxTurnedAway = 2) }
        val running = serve(queueLimit = 1, config = config)
        val bound = running.rig.config.threads
        val holder = held(running.port)
        val ioWaitsMs = mutableListOf<Long>()
        val serverThreads = mutableListOf<Int>()
        val answersMs = mutableListOf<Long>()
        Flood(running.port).use { flood ->
            holder.use {
                val until = System.nanoTime() + FLOOD.inWholeNanoseconds
                while (System.nanoTime() < until) {
                    ioWaitsMs += ioWaitMs()
                    serverThreads += serverThreads()
                    val asked = System.nanoTime()
                    holder.send(Http.list())
                    assertEquals(200, holder.answer().status, "the client in a slot is still served")
                    answersMs += (System.nanoTime() - asked) / 1_000_000
                    Thread.sleep(50)
                }
            }
            assertTrue(flood.opened.get() >= 100, "the flood came: ${flood.opened.get()} connections")
        }
        assertTrue(ioWaitsMs.max() < 50, "the app's IO dispatch waited (ms): $ioWaitsMs")
        assertTrue(serverThreads.max() <= bound, "server threads past its bound of $bound: $serverThreads")
        assertTrue(answersMs.max() < 1_000, "the held client's answers (ms): $answersMs")
    }

    @Test
    fun `the server runs on its own view of the IO it is given, limited to its configured threads`() {
        val config = ToolServerConfig(maxConnections = 3, maxTurnedAway = 1)
        val io = LimitRecorder()
        val host = serverHost(config, TimeSource.Monotonic, ToolServerEvents(), io = io)
        assertEquals(listOf(config.threads), io.asked)
        assertSame(io.view, host.io)
    }

    @Test
    @Timeout(PROBE_TIMEOUT_S)
    fun `the server accepts and answers while every IO thread of the app is taken`() {
        val running = serve()
        val release = CountDownLatch(1)
        val ioThreads = maxOf(IO_PARALLELISM, Runtime.getRuntime().availableProcessors())
        repeat(ioThreads) { scope.launch(Dispatchers.IO) { release.await() } }
        try {
            assertTrue(ioWaitMs(within = 300) >= 300, "the app's IO threads are all taken")
            Raw(running.port).use { raw ->
                raw.socket.soTimeout = 3_000
                raw.send(Http.list())
                assertEquals(200, raw.answer().status)
            }
        } finally {
            release.countDown()
        }
    }

    /**
     * How long the app's IO dispatcher takes to start a call, waiting at most [within] ms. Not with
     * `withContext`: a call cancelled while queued still waits for a thread to end it.
     */
    private fun ioWaitMs(within: Long = 5_000): Long {
        val ran = CountDownLatch(1)
        val started = System.nanoTime()
        scope.launch(Dispatchers.IO) { ran.countDown() }
        ran.await(within, TimeUnit.MILLISECONDS)
        return (System.nanoTime() - started) / 1_000_000
    }

    /** Threads in a server's blocking socket call: a [SocketConnection]'s, or accepting. */
    private fun serverThreads(): Int =
        Thread.getAllStackTraces().values.count { stack ->
            stack.any {
                it.className.startsWith(SocketConnection::class.java.name) ||
                    it.className.startsWith(ToolServer::class.java.name + "$")
            }
        }

    /**
     * Silent connections opened about every 2 ms, each held open [FLOOD_HOLD] (past the server's
     * linger, so a turned-away one lingers all of it) and at most [FLOOD_OPEN] at once, until closed
     * or [FLOOD_LIFETIME] passed; each waits at most 500 ms to connect.
     */
    private inner class Flood(
        port: Int,
    ) : AutoCloseable {
        val opened = AtomicInteger()

        @Volatile private var going = true
        private val thread =
            thread(name = "flood") {
                val open = ArrayDeque<Pair<Long, Socket>>()
                val until = System.nanoTime() + FLOOD_LIFETIME.inWholeNanoseconds
                try {
                    while (going && System.nanoTime() < until) {
                        val held = System.nanoTime() - FLOOD_HOLD.inWholeNanoseconds
                        while (open.size >= FLOOD_OPEN || open.firstOrNull()?.let { it.first < held } == true) {
                            open.removeFirst().second.close()
                        }
                        open.addLast(System.nanoTime() to (connected(port) ?: continue))
                        opened.incrementAndGet()
                        Thread.sleep(2)
                    }
                } finally {
                    open.forEach { it.second.close() }
                }
            }

        private fun connected(port: Int): Socket? {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(loopback, port), 500)
            } catch (
                @Suppress("SwallowedException") full: IOException,
            ) {
                // The backlog was full: the flood goes on.
                socket.close()
                return null
            }
            return socket
        }

        override fun close() {
            going = false
            thread.join(FLOOD_LIFETIME.inWholeMilliseconds)
        }
    }

    private fun eventually(check: () -> Boolean) = settles("the slot is free again", check)

    /**
     * Waits up to 10 s for [check] to hold, then asserts the result of its last run. [check] is not run
     * again once it holds: a check that opens a connection takes a permit the server gives back later.
     */
    private fun settles(
        what: String,
        check: () -> Boolean,
    ) {
        val until = System.nanoTime() + 10_000_000_000
        var held = check()
        while (!held && System.nanoTime() < until) {
            Thread.sleep(20)
            held = check()
        }
        assertTrue(held, what)
    }
}

/** A listening socket whose first [failures] accepts fail as a full descriptor table does, message and all. */
private class FailingAccepts(
    private val real: ServerSocket,
    private var failures: Int,
) : ServerSocket() {
    override fun accept(): Socket {
        if (failures-- > 0) throw IOException("Too many open files MARK_ACCEPT")
        return real.accept()
    }

    override fun isClosed(): Boolean = real.isClosed

    override fun getLocalSocketAddress(): java.net.SocketAddress = real.localSocketAddress

    override fun close() {
        real.close()
        super.close()
    }
}

/** A dispatcher nothing runs on: it records each limited view asked of it, and hands out [view] for each. */
private class LimitRecorder : CoroutineDispatcher() {
    val asked = mutableListOf<Int>()
    val view: CoroutineDispatcher = Executor { error("nothing runs on the recorded view") }.asCoroutineDispatcher()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ): Unit = error("nothing runs on the recorder")

    override fun limitedParallelism(
        parallelism: Int,
        name: String?,
    ): CoroutineDispatcher {
        asked += parallelism
        return view
    }
}

/** The backlog of a socket [ToolServerTest] binds for a server: the one the server binds its own with. */
private const val BACKLOG = 16

/** How many ports the test of the server's own binding tries, each found free, before it fails. */
private const val OWN_BINDING_TRIES = 3

/** How long one test connection may stay open: far past every answer here, well short of a hung run. */
private val CONNECTION_LIMIT = 30.seconds

/** How long the flood is measured, how long its thread may run at most; how long and how many it holds open. */
private val FLOOD = 2.seconds
private val FLOOD_LIFETIME = 10.seconds
private val FLOOD_HOLD = 1500.milliseconds
private const val FLOOD_OPEN = 600

/** Each test of the server's bounds fails past this, its connections and blocked threads let go. */
private const val PROBE_TIMEOUT_S = 60L

/** The threads of `Dispatchers.IO` on a machine of 64 cores or fewer (kotlinx.coroutines' default). */
private const val IO_PARALLELISM = 64
private const val CHUNK = 4096
