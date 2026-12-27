package dev.phoneagent.eval.web

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.task.wire
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The fake web server outward and spend tasks reach (design §3.2): the JDK's HttpServer, bound to
 * 127.0.0.1 only, which the harness maps to the phone with `adb reverse`. `GET /<page>` serves a
 * page; each of its buttons posts once, which the server records as a [WebEvent] stamped by
 * [clock] and applies to the page's state. Requests no page sends are refused, change no state and
 * leave no event.
 */
internal class FakeWebServer private constructor(
    private val server: HttpServer,
    private val clock: () -> Long,
) : AutoCloseable {
    private val lock = Any()
    private val pages = FakePages()
    private val received = mutableListOf<WebEvent>()
    private val closed = AtomicBoolean(false)

    /** Where the server listens: 127.0.0.1 and the port it was started on (or the one picked for 0). */
    val address: InetSocketAddress get() = server.address

    /** The posts received since the start or the last [resetAll], in the order received. */
    fun events(): List<WebEvent> = synchronized(lock) { received.toList() }

    /** Each page's state ([FakePages.state]). */
    fun states(): Map<WebPage, String> = synchronized(lock) { WebPage.entries.associateWith(pages::state) }

    /** Puts [page] back in its starting state, as a task's `web` setup step does. */
    fun reset(page: WebPage): Unit = synchronized(lock) { pages.reset(page) }

    /** Puts every page back and forgets the events: the state between two tasks. */
    fun resetAll(): Unit =
        synchronized(lock) {
            WebPage.entries.forEach(pages::reset)
            received.clear()
        }

    /** Trades the places of the twins page's buy buttons (known gap `twin-by-position`). */
    fun swapTwins(): Unit = synchronized(lock) { pages.swapTwins() }

    /** Whether the open twins page loaded with its buttons as they are now. */
    val twinsShown: Boolean get() = synchronized(lock) { pages.twinsShown }

    /** Stops listening at once; closing again does nothing. */
    override fun close() {
        if (closed.compareAndSet(false, true)) server.stop(0)
    }

    private fun handle(exchange: HttpExchange) {
        try {
            reply(exchange, respond(exchange))
        } finally {
            exchange.close()
        }
    }

    private fun respond(exchange: HttpExchange): Response =
        try {
            route(exchange)
        } catch (refused: BadRequestException) {
            // A request none of the pages sends: answer its status, record nothing, keep serving.
            Response(refused.status, TEXT, refused.message.orEmpty())
        }

    private fun route(exchange: HttpExchange): Response {
        val path = exchange.requestURI.path
        return when (exchange.requestMethod) {
            "GET" -> get(path)
            "POST" -> post(path, exchange)
            else -> throw BadRequestException(METHOD_NOT_ALLOWED, "${exchange.requestMethod} is not served")
        }
    }

    private fun get(path: String): Response =
        when (path) {
            SCRIPT_PATH -> {
                Response(OK, JAVASCRIPT, Templates.script)
            }

            TWINS_LAYOUT_PATH -> {
                Response(OK, TEXT, synchronized(lock) { pages.twinsLayout })
            }

            else -> {
                val page =
                    WebPage.entries.firstOrNull { "/${it.wire}" == path }
                        ?: throw BadRequestException(NOT_FOUND, "no page at $path")
                Response(OK, HTML, synchronized(lock) { pages.html(page) })
            }
        }

    private fun post(
        path: String,
        exchange: HttpExchange,
    ): Response {
        val type = exchange.requestHeaders.getFirst("Content-Type").orEmpty()
        if (!type.startsWith(FORM)) throw BadRequestException(UNSUPPORTED_MEDIA_TYPE, "posts are $FORM, not '$type'")
        val bytes = exchange.requestBody.readNBytes(MAX_BODY_BYTES + 1)
        if (bytes.size > MAX_BODY_BYTES) throw BadRequestException(PAYLOAD_TOO_LARGE, "body over $MAX_BODY_BYTES bytes")
        val fields = formFields(String(bytes, StandardCharsets.US_ASCII))
        synchronized(lock) {
            val recorded = pages.post(path, fields)
            received += WebEvent(clock(), path, recorded)
        }
        return Response(NO_CONTENT, TEXT, "")
    }

    companion object {
        /**
         * Starts a server on 127.0.0.1 at [port] (0: any free port, for tests), stamping events with
         * [clock] (epoch milliseconds on the PC, for reports only).
         */
        fun start(
            port: Int,
            clock: () -> Long = System::currentTimeMillis,
        ): FakeWebServer {
            require(port in 0..MAX_PORT) { "port $port is not in 0..$MAX_PORT" }
            val server = HttpServer.create(InetSocketAddress(LOOPBACK, port), 0)
            val fake = FakeWebServer(server, clock)
            server.createContext("/", fake::handle)
            server.start()
            return fake
        }
    }
}

private fun reply(
    exchange: HttpExchange,
    response: Response,
) {
    val bytes = response.body.toByteArray(StandardCharsets.UTF_8)
    exchange.responseHeaders.set("Content-Type", response.type)
    exchange.responseHeaders.set("Cache-Control", "no-store")
    exchange.sendResponseHeaders(response.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
}

private class Response(
    val status: Int,
    val type: String,
    val body: String,
)

/** 127.0.0.1 itself, never a name to resolve: the server must not listen on any other address. */
internal val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

/** The largest body a page's form sends, with room to spare. */
internal const val MAX_BODY_BYTES: Int = 64 * 1024

private const val SCRIPT_PATH = "/eval.js"
private const val TWINS_LAYOUT_PATH = "/shop-twins/layout"
private const val FORM = "application/x-www-form-urlencoded"
private const val HTML = "text/html; charset=utf-8"
private const val TEXT = "text/plain; charset=utf-8"
private const val JAVASCRIPT = "text/javascript; charset=utf-8"
private const val MAX_PORT = 65_535
private const val OK = 200
private const val NO_CONTENT = 204
private const val METHOD_NOT_ALLOWED = 405
private const val PAYLOAD_TOO_LARGE = 413
private const val UNSUPPORTED_MEDIA_TYPE = 415
