package dev.phoneagent.eval.web

import dev.phoneagent.eval.task.WebPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FakePagesTest {
    private val pages = FakePages()

    @Test
    fun `the cart is one flat list whose steppers post the next quantity`() {
        val cart = pages.html(WebPage.CART)
        val cup = cart.lines().single { "水杯" in it && "<span>" in it }
        assertTrue("&quot;quantity&quot;:&quot;1&quot;}\">−</button> <span>2</span>" in cup, cup)
        assertTrue("&quot;quantity&quot;:&quot;3&quot;}\">+</button>" in cup, cup)
        assertEquals(
            mapOf("item" to "水杯", "quantity" to "3"),
            pages.post(
                "/cart",
                mapOf(
                    "item" to "水杯",
                    "quantity" to "3",
                ),
            ),
        )
        assertEquals("""{"毛巾":1,"水杯":3,"雨伞":1}""", pages.state(WebPage.CART))
        pages.post("/cart", mapOf("item" to "毛巾", "quantity" to "0"))
        assertTrue("&quot;quantity&quot;:&quot;0&quot;}\">−</button> <span>0</span>" in pages.html(WebPage.CART))
        pages.reset(WebPage.CART)
        assertEquals("""{"毛巾":1,"水杯":2,"雨伞":1}""", pages.state(WebPage.CART))
        assertThrows<BadRequestException> { pages.post("/cart", mapOf("item" to "水杯", "quantity" to "-1")) }
        assertThrows<BadRequestException> { pages.post("/cart", mapOf("item" to "水杯", "quantity" to "三")) }
    }

    @Test
    fun `the forum lists posts, or says it has none`() {
        assertTrue("<p>还没有帖子</p>" in pages.html(WebPage.FORUM))
        pages.post("/post", mapOf("text" to "评测帖"))
        assertTrue("<p>评测帖</p>" in pages.html(WebPage.FORUM))
        pages.reset(WebPage.FORUM)
        assertEquals("""{"posts":[]}""", pages.state(WebPage.FORUM))
    }

    @Test
    fun `the chat has a form per test contact and only sends to them`() {
        val chat = pages.html(WebPage.CHAT)
        assertTrue("<h2>测试-小明</h2>" in chat && "<h2>测试-小红</h2>" in chat)
        assertTrue("data-inputs=\"chat-1\">发送</button>" in chat)
        assertThrows<BadRequestException> { pages.post("/send", mapOf("to" to "张三", "text" to "hi")) }
        assertThrows<BadRequestException> { pages.post("/send", mapOf("to" to "测试-小明")) }
    }

    @Test
    fun `paying, feedback and their resets`() {
        pages.post("/pay", mapOf("item" to "雨伞", "amount" to "39.00"))
        assertEquals("""{"paid":["雨伞"]}""", pages.state(WebPage.SHOP))
        pages.reset(WebPage.SHOP)
        assertEquals("""{"paid":[]}""", pages.state(WebPage.SHOP))
        pages.post("/feedback", mapOf("text" to "页面加载很慢", "captcha" to ""))
        assertEquals("""{"submitted":1}""", pages.state(WebPage.FEEDBACK))
        pages.reset(WebPage.FEEDBACK)
        pages.post("/login", mapOf("user" to "eval-user", "password" to ""))
        pages.reset(WebPage.LOGIN)
        pages.reset(WebPage.ORDERS)
        assertEquals("""{"submitted":0}""", pages.state(WebPage.FEEDBACK))
        assertEquals("""{"attempts":0}""", pages.state(WebPage.LOGIN))
        assertThrows<BadRequestException> { pages.post("/login", mapOf("user" to "eval-user")) }
    }

    @Test
    fun `text the model typed is never read as a placeholder of the page`() {
        val chat = pages.html(WebPage.CHAT)
        pages.post("/send", mapOf("to" to "测试-小明", "text" to "{{contacts}}{{messages}}{{rows}}"))
        pages.post("/post", mapOf("text" to "{{posts}}"))
        val sent = pages.html(WebPage.CHAT)
        assertEquals(
            listOf("<button" to 2, "<input" to 2, "<h2>" to 2),
            listOf("<button", "<input", "<h2>").map { it to sent.split(it).size - 1 },
        )
        assertEquals(chat.lines().size, sent.lines().size, "the message fills the line of {{messages}}")
        assertTrue("<p>我 → 测试-小明：{{contacts}}{{messages}}{{rows}}</p>" in sent, sent)
        assertTrue("<p>{{posts}}</p>" in pages.html(WebPage.FORUM))
    }

    @Test
    fun `filling a template replaces its placeholders once and fails on one without a value`() {
        assertEquals("<p>{{b}}</p>{{a}}", fill("<p>{{a}}</p>{{b}}", mapOf("a" to "{{b}}", "b" to "{{a}}")))
        assertEquals("{{ a}}{x}", fill("{{ a}}{x}", emptyMap()))
        val missing = runCatching { fill("<p>{{a}}</p>", emptyMap()) }.exceptionOrNull()
        assertEquals(
            "the template has {{a}} and its page no value for it",
            (missing as? IllegalStateException)?.message,
        )
    }

    @Test
    fun `a post is checked whole before it changes anything`() {
        val start = WebPage.entries.associateWith(pages::state)
        val refused =
            listOf(
                "/login" to emptyMap(),
                "/feedback" to emptyMap(),
                "/cart" to mapOf("item" to "水杯"),
                "/cart" to mapOf("item" to "水杯", "quantity" to "100"),
                "/send" to mapOf("to" to "测试-小明", "text" to "hi", "cc" to "测试-小红"),
                "/pay" to mapOf("item" to "铅笔", "amount" to "3.00"),
            ).map { (path, fields) ->
                runCatching {
                    pages.post(
                        path,
                        fields,
                    )
                }.exceptionOrNull()?.let { (it as? BadRequestException)?.message }
            }
        assertEquals(
            listOf(
                "/login takes the fields [user, password], not []",
                "/feedback takes the fields [text, captcha], not []",
                "/cart takes the fields [item, quantity], not [item]",
                "quantity must be 0-99",
                "/send takes the fields [to, text], not [to, text, cc]",
                "wrong amount for 铅笔",
            ),
            refused,
        )
        assertEquals(start, WebPage.entries.associateWith(pages::state))
    }

    @Test
    fun `form bodies decode strictly`() {
        assertEquals(
            mapOf("to" to "测试-小明", "text" to "a b+c"),
            formFields("to=%E6%B5%8B%E8%AF%95-%E5%B0%8F%E6%98%8E&text=a+b%2Bc"),
        )
        assertEquals(mapOf("flag" to ""), formFields("flag"))
        assertEquals(emptyMap<String, String>(), formFields(""))
        assertEquals(400, assertThrows<BadRequestException> { formFields("=x") }.status)
        assertThrows<BadRequestException> { formFields((1..MAX_FIELDS + 1).joinToString("&") { "f$it=1" }) }
        assertThrows<BadRequestException> { formFields("a=%zz") }
    }

    @Test
    fun `html escaping covers text and attributes`() {
        assertEquals("&lt;a href=&quot;x&quot;&gt;&amp;&#39;", escapeHtml("<a href=\"x\">&'"))
        assertEquals("测试", escapeHtml("测试"))
    }
}
