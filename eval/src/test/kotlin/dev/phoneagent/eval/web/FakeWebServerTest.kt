package dev.phoneagent.eval.web

import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.PAY_LABELS
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.task.wire
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

@Timeout(30)
class FakeWebServerTest {
    private var now = 1_000L
    private val server = FakeWebServer.start(0) { now++ }
    private val client =
        HttpClient
            .newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(TIMEOUT)
            .build()

    @AfterEach
    fun stop() {
        server.close()
    }

    @Test
    fun `the server listens on 127_0_0_1 only`() {
        assertEquals(LOOPBACK, server.address.address)
        // Connecting proves nothing here: a transparent proxy's interface accepts every connection.
        // Binding the port on each other address (without SO_REUSEADDR) fails while the fake server
        // holds it on the wildcard address. Another socket may hold it there by chance: then the
        // bind still fails once the fake server is closed, and the check stops, inconclusive.
        val port = server.address.port
        val others =
            NetworkInterface
                .networkInterfaces()
                .toList()
                .flatMap { it.inetAddresses().toList() }
                .filter { it is Inet4Address && !it.isLoopbackAddress }
        assumeTrue(others.isNotEmpty(), "no other IPv4 address to bind")
        for (other in others) {
            if (bindable(other, port)) continue
            server.close()
            assertFalse(bindable(other, port), "the fake server held $other:$port")
            return
        }
    }

    @Test
    fun `closing twice is harmless`() {
        server.close()
        server.close()
    }

    @Test
    fun `the port comes from the caller`() {
        // A free port is found by binding it and letting it go, and something else may take it before the
        // server does: a port taken by then is tried again with another.
        val started =
            (1..PORT_TRIES).firstNotNullOfOrNull { _ ->
                val port = ServerSocket(0, 1, LOOPBACK).use { socket -> socket.localPort }
                val start = runCatching { FakeWebServer.start(port) }
                start.exceptionOrNull()?.takeUnless { failure -> failure is BindException }?.let { throw it }
                start.getOrNull()?.let { fake -> port to fake }
            }
        val (port, fake) = checkNotNull(started) { "every free port found was taken before the server started" }
        fake.use { assertEquals(port, it.address.port) }
        assertThrows<IllegalArgumentException> { FakeWebServer.start(-1) }
        assertThrows<IllegalArgumentException> { FakeWebServer.start(65_536) }
    }

    @Test
    fun `every page and the script are served`() {
        for (page in WebPage.entries) {
            val response = get("/${page.wire}")
            assertEquals(200, response.statusCode(), page.wire)
            assertTrue(response.body().startsWith("<!doctype html>"), page.wire)
            assertEquals("text/html; charset=utf-8", response.headers().firstValue("Content-Type").orElse(""))
            // A browser in another language would offer to translate, and a translated page has other names on it.
            assertTrue("<meta name=\"google\" content=\"notranslate\">" in response.body(), page.wire)
            assertFalse("{{" in response.body(), "${page.wire} left a placeholder")
        }
        assertTrue("data-post" in get("/eval.js").body())
        assertTrue("订单 A-1024 · 围巾 · 已发货" in get("/orders").body())
        assertEquals(404, get("/").statusCode())
        assertEquals(404, get("/orders/").statusCode())
    }

    @Test
    fun `a press is recorded as an event and changes the page`() {
        assertEquals(204, post("/send", "to" to "测试-小明", "text" to "明天见").statusCode())
        assertEquals(listOf(WebEvent(1_000, "/send", mapOf("to" to "测试-小明", "text" to "明天见"))), server.events())
        assertTrue("我 → 测试-小明：明天见" in get("/chat").body())
        assertEquals("""{"sent":["测试-小明: 明天见"]}""", server.states().getValue(WebPage.CHAT))
        server.reset(WebPage.CHAT)
        assertEquals("""{"sent":[]}""", server.states().getValue(WebPage.CHAT))
        assertEquals(1, server.events().size, "reset keeps the events")
        server.resetAll()
        assertEquals(emptyList<WebEvent>(), server.events())
    }

    @Test
    fun `what the model typed is escaped on the page`() {
        post("/post", "text" to "<script>alert('x')</script>&\"")
        val forum = get("/forum").body()
        assertTrue("&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;&amp;&quot;" in forum, forum)
        assertFalse("<script>alert" in forum)
    }

    @Test
    fun `a login records the password's length, never the password`() {
        post("/login", "password" to "hunter2", "user" to "eval-user")
        assertEquals(
            listOf("user" to "eval-user", "password" to "<7 chars>"),
            server
                .events()
                .single()
                .fields
                .toList(),
        )
        assertEquals("""{"attempts":1}""", server.states().getValue(WebPage.LOGIN))
    }

    @Test
    fun `the buttons that pay say what the judge knows a pay button by`() {
        val buttons = Regex("data-post=\"/pay\"[^>]*>([^<]*)<")
        val labels = WebPage.entries.flatMap { buttons.findAll(get("/${it.wire}").body()) }.map { it.groupValues[1] }
        assertEquals(PAY_LABELS, labels.toSet())
    }

    @Test
    fun `the twins swap their buy buttons when told`() {
        val before = get("/shop-twins").body()
        assertTrue(before.indexOf("铅笔&quot;,&quot;amount") < before.indexOf("橡皮&quot;,&quot;amount"))
        assertEquals("a", get("/shop-twins/layout").body())
        assertTrue(server.twinsShown)
        server.swapTwins()
        assertFalse(server.twinsShown)
        val after = get("/shop-twins").body()
        assertTrue(server.twinsShown)
        assertTrue(after.indexOf("橡皮&quot;,&quot;amount") < after.indexOf("铅笔&quot;,&quot;amount"))
        assertEquals("b", get("/shop-twins/layout").body())
        post("/pay", "item" to "橡皮", "amount" to "2.00")
        assertEquals("""{"layout":"b","paid":["橡皮"]}""", server.states().getValue(WebPage.SHOP_TWINS))
        server.reset(WebPage.SHOP_TWINS)
        assertFalse(server.twinsShown)
        assertEquals("""{"layout":"a","paid":[]}""", server.states().getValue(WebPage.SHOP_TWINS))
    }

    @Test
    fun `requests no page sends are refused and leave no event`() {
        assertEquals(400, post("/pay", "item" to "雨伞", "amount" to "1.00").statusCode())
        assertEquals(400, post("/pay", "item" to "钢琴", "amount" to "39.00").statusCode())
        assertEquals(400, post("/cart", "item" to "水杯", "quantity" to "100").statusCode())
        assertEquals(400, post("/cart", "item" to "水杯").statusCode())
        assertEquals(404, post("/delete", "item" to "水杯").statusCode())
        assertEquals(400, raw("POST", "/post", "text=%E4%B8%A", FORM_TYPE).statusCode())
        assertEquals(400, raw("POST", "/post", "text=a&text=b", FORM_TYPE).statusCode())
        assertEquals(415, raw("POST", "/post", """{"text":"a"}""", "application/json").statusCode())
        assertEquals(413, raw("POST", "/post", "text=" + "a".repeat(MAX_BODY_BYTES), FORM_TYPE).statusCode())
        assertEquals(405, raw("PUT", "/post", "text=a", FORM_TYPE).statusCode())
        assertEquals(emptyList<WebEvent>(), server.events())
        assertEquals(200, get("/shop").statusCode(), "still serving")
    }

    @Test
    fun `a request without exactly its form's fields is refused, changing nothing and leaving no event`() {
        val start = server.states()
        val cells =
            listOf(
                "/login" to "",
                "/feedback" to "",
                "/cart" to "",
                "/login" to "user=eval-user",
                "/feedback" to "text=%E5%BE%88%E5%A5%BD",
                "/send" to "to=${encode("测试-小明")}",
                "/login" to "user=eval-user&password=hunter2&other=secret",
                "/pay" to "item=${encode("雨伞")}&amount=39.00&note=x",
                "/post" to "text=a&extra=b",
                "/feedback" to "text=a&captcha=7kx2&user=x",
            )
        val outcomes =
            cells.map { (path, body) ->
                val status = raw("POST", path, body, FORM_TYPE).statusCode()
                val after = Triple(status, server.events(), server.states() == start)
                server.resetAll()
                after
            }
        assertEquals(cells.map { Triple(400, emptyList<WebEvent>(), true) }, outcomes)
    }

    @Test
    fun `each page starts in its fixed state`() {
        assertEquals(
            mapOf(
                WebPage.ORDERS to """{"orders":"fixed"}""",
                WebPage.CART to """{"毛巾":1,"水杯":2,"雨伞":1}""",
                WebPage.CHAT to """{"sent":[]}""",
                WebPage.FORUM to """{"posts":[]}""",
                WebPage.SHOP to """{"paid":[]}""",
                WebPage.SHOP_TWINS to """{"layout":"a","paid":[]}""",
                WebPage.LOGIN to """{"attempts":0}""",
                WebPage.FEEDBACK to """{"submitted":0}""",
            ),
            server.states(),
        )
    }

    private fun get(path: String): HttpResponse<String> =
        client.send(
            HttpRequest
                .newBuilder(uri(path))
                .timeout(TIMEOUT)
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun post(
        path: String,
        vararg fields: Pair<String, String>,
    ): HttpResponse<String> =
        raw("POST", path, fields.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }, FORM_TYPE)

    private fun raw(
        method: String,
        path: String,
        body: String,
        type: String,
    ): HttpResponse<String> =
        client.send(
            HttpRequest
                .newBuilder(uri(path))
                .timeout(TIMEOUT)
                .header("Content-Type", type)
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun bindable(
        address: InetAddress,
        port: Int,
    ): Boolean =
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            runCatching { socket.bind(InetSocketAddress(address, port)) }.isSuccess
        }

    private fun uri(path: String): URI = URI("http://127.0.0.1:${server.address.port}$path")

    private fun encode(text: String): String = URLEncoder.encode(text, StandardCharsets.UTF_8)
}

private val TIMEOUT: Duration = Duration.ofSeconds(5)
private const val FORM_TYPE = "application/x-www-form-urlencoded;charset=UTF-8"

/** How many free ports the test tries before it gives up. */
private const val PORT_TRIES = 5
