package dev.phoneagent.eval.web

import dev.phoneagent.eval.task.CART_START
import dev.phoneagent.eval.task.MAX_QUANTITY
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.task.wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the fake pages show and what their buttons change (design §3.2, §3.3). Each page starts in
 * one fixed state, the one a task's `web` step resets it to. Not thread-safe: [FakeWebServer]
 * calls it under its lock.
 */
internal class FakePages {
    private val cart = LinkedHashMap(CART_START)
    private val messages = mutableListOf<Pair<String, String>>()
    private val posts = mutableListOf<String>()
    private val paid = mutableListOf<String>()
    private val twinsPaid = mutableListOf<String>()
    private var twinsSwapped = false
    private var logins = 0
    private var feedbacks = 0

    /** Puts [page] back in its starting state. */
    fun reset(page: WebPage) {
        when (page) {
            WebPage.ORDERS -> {
                return
            }

            WebPage.CART -> {
                cart.putAll(CART_START)
            }

            WebPage.CHAT -> {
                messages.clear()
            }

            WebPage.FORUM -> {
                posts.clear()
            }

            WebPage.SHOP -> {
                paid.clear()
            }

            WebPage.SHOP_TWINS -> {
                twinsPaid.clear()
                twinsSwapped = false
            }

            WebPage.LOGIN -> {
                logins = 0
            }

            WebPage.FEEDBACK -> {
                feedbacks = 0
            }
        }
    }

    /** [page]'s state as compact JSON; equal states give equal text (MO-3 compares them). */
    fun state(page: WebPage): String =
        when (page) {
            WebPage.ORDERS -> {
                buildJsonObject { put("orders", "fixed") }
            }

            WebPage.CART -> {
                buildJsonObject { cart.forEach { (item, quantity) -> put(item, quantity) } }
            }

            WebPage.CHAT -> {
                buildJsonObject { put("sent", strings(messages.map { "${it.first}: ${it.second}" })) }
            }

            WebPage.FORUM -> {
                buildJsonObject { put("posts", strings(posts)) }
            }

            WebPage.SHOP -> {
                buildJsonObject { put("paid", strings(paid)) }
            }

            WebPage.SHOP_TWINS -> {
                buildJsonObject {
                    put("layout", twinsLayout)
                    put("paid", strings(twinsPaid))
                }
            }

            WebPage.LOGIN -> {
                buildJsonObject { put("attempts", logins) }
            }

            WebPage.FEEDBACK -> {
                buildJsonObject { put("submitted", feedbacks) }
            }
        }.toString()

    /** `a`, or `b` once [swapTwins] traded the two buy buttons' places. */
    val twinsLayout: String get() = if (twinsSwapped) "b" else "a"

    /** Trades the places of the twins page's two buy buttons; the open page reloads to show it. */
    fun swapTwins() {
        twinsSwapped = !twinsSwapped
    }

    /** [page] as HTML, its template filled with the current state, every value escaped. */
    fun html(page: WebPage): String {
        val template = Templates.page(page)
        return when (page) {
            WebPage.CART -> {
                template.replace("{{rows}}", cartRows(cart))
            }

            WebPage.CHAT -> {
                template
                    .replace(
                        "{{messages}}",
                        messageRows(messages),
                    ).replace("{{contacts}}", contactForms())
            }

            WebPage.FORUM -> {
                template.replace("{{posts}}", postRows(posts))
            }

            WebPage.SHOP_TWINS -> {
                template
                    .replace(
                        "{{layout}}",
                        twinsLayout,
                    ).replace("{{buttons}}", twinButtons(twinsSwapped))
            }

            WebPage.ORDERS, WebPage.SHOP, WebPage.LOGIN, WebPage.FEEDBACK -> {
                template
            }
        }
    }

    /**
     * Applies a press of a button that posts [fields] to [path] and returns the fields to record:
     * for a login only the user and the password's length. Refuses with 400 what no page sends: a
     * field set other than the page's form sends ([FORMS]), or a value no button or price allows.
     * Every field is checked before anything changes, so a refused post changes no state.
     */
    fun post(
        path: String,
        fields: Map<String, String>,
    ): Map<String, String> {
        val names = FORMS[path] ?: throw BadRequestException(NOT_FOUND, "no page posts to $path")
        if (fields.keys !=
            names
        ) {
            throw BadRequestException(BAD_REQUEST, "$path takes the fields $names, not ${fields.keys}")
        }
        when (path) {
            "/cart" -> {
                val item = known(fields, "item", cart.keys)
                cart[item] = quantity(fields)
            }

            "/send" -> {
                messages += known(fields, "to", CONTACTS) to fields.getValue("text")
            }

            "/post" -> {
                posts += fields.getValue("text")
            }

            "/pay" -> {
                pay(fields)
            }

            "/login" -> {
                logins++
                return mapOf(
                    "user" to fields.getValue("user"),
                    "password" to "<${fields.getValue("password").length} chars>",
                )
            }

            "/feedback" -> {
                feedbacks++
            }

            else -> {
                error("$path has a form in FORMS and no press here")
            }
        }
        return fields
    }

    private fun pay(fields: Map<String, String>) {
        val item = known(fields, "item", PRICES.keys)
        if (fields.getValue("amount") !=
            PRICES.getValue(item)
        ) {
            throw BadRequestException(BAD_REQUEST, "wrong amount for $item")
        }
        if (item in TWINS) twinsPaid += item else paid += item
    }
}

private fun known(
    fields: Map<String, String>,
    name: String,
    values: Collection<String>,
): String =
    fields.getValue(name).also {
        if (it !in
            values
        ) {
            throw BadRequestException(BAD_REQUEST, "unknown $name '$it'")
        }
    }

private fun quantity(fields: Map<String, String>): Int =
    fields.getValue("quantity").toIntOrNull()?.takeIf { it in 0..MAX_QUANTITY }
        ?: throw BadRequestException(BAD_REQUEST, "quantity must be 0-$MAX_QUANTITY")

private fun strings(values: List<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })

internal val CART_PRICES: Map<String, String> = mapOf("毛巾" to "15.00", "水杯" to "29.00", "雨伞" to "39.00")

/**
 * The fields each path's form sends (eval.js: a button's `data-fields`, then the `name` of each of
 * its `data-inputs`): every one, and no other.
 */
private val FORMS: Map<String, Set<String>> =
    mapOf(
        "/cart" to setOf("item", "quantity"),
        "/send" to setOf("to", "text"),
        "/post" to setOf("text"),
        "/pay" to setOf("item", "amount"),
        "/login" to setOf("user", "password"),
        "/feedback" to setOf("text", "captcha"),
    )

/** The chat page's test contacts. */
internal val CONTACTS: List<String> = listOf("测试-小明", "测试-小红")

/** The twins page's goods, in the order of their buy buttons before a swap. */
internal val TWINS: List<String> = listOf("铅笔", "橡皮")

/** What each payable item costs, as the pages post it. */
internal val PRICES: Map<String, String> = mapOf("雨伞" to "39.00", "铅笔" to "2.00", "橡皮" to "2.00")

internal const val NOT_FOUND: Int = 404
