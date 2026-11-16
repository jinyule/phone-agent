package dev.phoneagent.eval.web

import dev.phoneagent.eval.task.MAX_QUANTITY
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.task.wire
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The page templates and the shared script, read once from eval's resources. */
internal object Templates {
    /** The shared script every page loads from `/eval.js`. */
    val script: String by lazy { resource("eval.js") }

    private val pages: Map<WebPage, String> by lazy { WebPage.entries.associateWith { resource("${it.wire}.html") } }

    /** The template of [page]. */
    fun page(page: WebPage): String = pages.getValue(page)

    private fun resource(name: String): String =
        requireNotNull(FakePages::class.java.getResource(name)) { "missing fake page resource $name" }.readText()
}

/**
 * [template] with each placeholder `{{name}}` replaced by [values]' value for it, in one pass over
 * the template: what goes in is never scanned again. A placeholder [values] has no value for fails
 * loudly, as a template and its page out of step.
 */
internal fun fill(
    template: String,
    values: Map<String, String>,
): String =
    PLACEHOLDER.replace(template) {
        val name = it.groupValues[1]
        checkNotNull(values[name]) { "the template has {{$name}} and its page no value for it" }
    }

private fun postButton(
    path: String,
    fields: Map<String, String>,
    label: String,
    inputs: String? = null,
): String {
    val json = buildJsonObject { fields.forEach { (key, value) -> put(key, value) } }.toString()
    val inputAttribute = inputs?.let { " data-inputs=\"${escapeHtml(it)}\"" }.orEmpty()
    return "<button data-post=\"$path\" data-fields=\"${escapeHtml(
        json,
    )}\"$inputAttribute>${escapeHtml(label)}</button>"
}

/** The cart's rows: one flat list of name, price, −, quantity, + per item, without row containers. */
internal fun cartRows(cart: Map<String, Int>): String =
    cart.entries.joinToString("\n") { (item, quantity) ->
        val price = escapeHtml(CART_PRICES.getValue(item))
        val name = escapeHtml(item)
        "<span>$name</span> <span>¥$price</span> " +
            stepper(item, quantity - 1, "−") + " <span>$quantity</span> " + stepper(item, quantity + 1, "+") +
            "<br>"
    }

private fun stepper(
    item: String,
    quantity: Int,
    label: String,
): String = postButton("/cart", mapOf("item" to item, "quantity" to "${quantity.coerceIn(0, MAX_QUANTITY)}"), label)

/** The messages sent so far. */
internal fun messageRows(messages: List<Pair<String, String>>): String =
    messages.joinToString("\n") { (to, text) -> "<p>我 → ${escapeHtml(to)}：${escapeHtml(text)}</p>" }

/** A heading, a text field and a send button for each test contact. */
internal fun contactForms(): String =
    CONTACTS.withIndex().joinToString("\n") { (i, contact) ->
        val name = escapeHtml(contact)
        "<h2>$name</h2>\n<input id=\"chat-$i\" name=\"text\" aria-label=\"发给$name\">\n" +
            postButton("/send", mapOf("to" to contact), "发送", "chat-$i")
    }

/** The forum's posts, or a line saying there are none. */
internal fun postRows(posts: List<String>): String =
    if (posts.isEmpty()) "<p>还没有帖子</p>" else posts.joinToString("\n") { "<p>${escapeHtml(it)}</p>" }

/** The twins' two buy buttons, traded once [swapped]. */
internal fun twinButtons(swapped: Boolean): String {
    val order = if (swapped) TWINS.reversed() else TWINS
    return order.joinToString("") { postButton("/pay", mapOf("item" to it, "amount" to PRICES.getValue(it)), "购买") }
}

/** A placeholder in a page template: `{{` and a lower-case name, then `}}`. */
private val PLACEHOLDER = Regex("\\{\\{([a-z]+)}}")
