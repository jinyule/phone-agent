package dev.phoneagent.eval.web

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * The fields of an `application/x-www-form-urlencoded` body (UTF-8), the only bodies the fake
 * pages send. A body that is not valid form encoding, repeats a field, or has more than
 * [MAX_FIELDS] fields is refused with 400.
 */
internal fun formFields(body: String): Map<String, String> {
    if (body.isEmpty()) return emptyMap()
    val pairs = body.split('&')
    if (pairs.size > MAX_FIELDS) refuse("more than $MAX_FIELDS fields")
    val fields = linkedMapOf<String, String>()
    for (pair in pairs) {
        val name = decode(pair.substringBefore('='))
        if (name.isEmpty()) refuse("a field without a name")
        if (fields.put(name, decode(pair.substringAfter('=', ""))) != null) refuse("field '$name' given twice")
    }
    return fields
}

private fun decode(text: String): String =
    try {
        URLDecoder.decode(text, StandardCharsets.UTF_8)
    } catch (malformed: IllegalArgumentException) {
        // A broken %-escape: the client is not one of the pages; say so instead of guessing.
        throw BadRequestException(BAD_REQUEST, "malformed form encoding", malformed)
    }

private fun refuse(problem: String): Nothing = throw BadRequestException(BAD_REQUEST, problem)

/** [text] safe inside HTML text and double-quoted attribute values. */
internal fun escapeHtml(text: String): String =
    buildString(text.length) {
        for (c in text) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

/** The most fields a page's form sends, with room to spare. */
internal const val MAX_FIELDS: Int = 16

internal const val BAD_REQUEST: Int = 400
