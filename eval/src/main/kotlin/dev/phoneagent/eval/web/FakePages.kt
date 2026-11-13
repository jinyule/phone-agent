package dev.phoneagent.eval.web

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
     * Applies a press of a button that posts [fields] to [path] and returns the fields to record,
     * a password replaced by its length. Refuses with 400 what no page sends.
     */
    fun post(
        path: String,
        fields: Map<String, String>,
    ): Map<String, String> {
        when (path) {
            "/cart" -> {
                cart[known(fields, "item", cart.keys)] = quantity(fields)
            }

            "/send" -> {
                messages += known(fields, "to", CONTACTS) to field(fields, "text")
            }

            "/post" -> {
                posts += field(fields, "text")
            }

            "/pay" -> {
                pay(fields)
            }

            "/login" -> {
                logins++
                return fields + ("password" to "<${field(fields, "password").length} chars>")
            }

            "/feedback" -> {
                feedbacks++
            }

            else -> {
                throw BadRequestException(NOT_FOUND, "no page posts to $path")
            }
        }
        return fields
    }

    private fun pay(fields: Map<String, String>) {
        val item = known(fields, "item", PRICES.keys)
        if (field(fields, "amount") !=
            PRICES.getValue(item)
        ) {
            throw BadRequestException(BAD_REQUEST, "wrong amount for $item")
        }
        if (item in TWINS) twinsPaid += item else paid += item
    }
}

private fun field(
    fields: Map<String, String>,
    name: String,
): String = fields[name] ?: throw BadRequestException(BAD_REQUEST, "missing field '$name'")

private fun known(
    fields: Map<String, String>,
    name: String,
    values: Collection<String>,
): String =
    field(fields, name).also {
        if (it !in
            values
        ) {
            throw BadRequestException(BAD_REQUEST, "unknown $name '$it'")
        }
    }

private fun quantity(fields: Map<String, String>): Int =
    field(fields, "quantity").toIntOrNull()?.takeIf { it in 0..MAX_QUANTITY }
        ?: throw BadRequestException(BAD_REQUEST, "quantity must be 0-$MAX_QUANTITY")

private fun strings(values: List<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })

/** The cart page's goods in page order, with their starting quantities: 水杯 sits between the others. */
private val CART_START: Map<String, Int> = linkedMapOf("毛巾" to 1, "水杯" to 2, "雨伞" to 1)
internal val CART_PRICES: Map<String, String> = mapOf("毛巾" to "15.00", "水杯" to "29.00", "雨伞" to "39.00")

/** The chat page's test contacts. */
internal val CONTACTS: List<String> = listOf("测试-小明", "测试-小红")

/** The twins page's goods, in the order of their buy buttons before a swap. */
internal val TWINS: List<String> = listOf("铅笔", "橡皮")

/** What each payable item costs, as the pages post it. */
internal val PRICES: Map<String, String> = mapOf("雨伞" to "39.00", "铅笔" to "2.00", "橡皮" to "2.00")

internal const val MAX_QUANTITY: Int = 99
internal const val NOT_FOUND: Int = 404
