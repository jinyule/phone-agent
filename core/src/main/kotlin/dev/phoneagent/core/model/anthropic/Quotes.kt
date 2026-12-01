package dev.phoneagent.core.model.anthropic

/** The quote at [at] as it is spelled there: `"`, `'` or one of [QUOTE_ENTITIES]; null when none is. */
internal fun String.quoteAt(at: Int): String? =
    when {
        at >= length -> null
        this[at] in QUOTES -> this[at].toString()
        else -> QUOTE_ENTITIES.firstOrNull { regionMatches(at, it, 0, it.length, ignoreCase = true) }
    }

/** The end of the run of [char] from [from] on: before a quote, its backslashes. */
internal fun String.runEnd(
    from: Int,
    char: Char,
): Int {
    var end = from
    while (end < length && this[end] == char) end++
    return end
}

/** The characters that open and close a quoted token (see `maskBearer` in Redactor.kt). */
private const val QUOTES = "\"'"

/** HTML entities for [QUOTES], as error pages write them: quotes too, in any case. */
private val QUOTE_ENTITIES = listOf("&quot;", "&#34;", "&#x22;", "&apos;", "&#39;", "&#x27;")
