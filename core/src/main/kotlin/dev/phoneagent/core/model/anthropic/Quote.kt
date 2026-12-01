package dev.phoneagent.core.model.anthropic

/** A quote as written: how it is spelled (see [quoteAt]) and the index right after it. */
internal class Quote(
    val spelling: String,
    val end: Int,
)

/**
 * The quote at [at]: `"`, `'`, `&quot;` or `&apos;` ([SPELLED_QUOTES], in any case), each its own
 * spelling, or a numeric reference to `"` or `'` ([numericQuoteAt]); null when none is there.
 */
internal fun String.quoteAt(at: Int): Quote? =
    SPELLED_QUOTES
        .firstOrNull { regionMatches(at, it, 0, it.length, ignoreCase = true) }
        ?.let { Quote(it, at + it.length) }
        ?: numericQuoteAt(at)

/** The index of the next quote of [spelling] from [from] on; the end of the text when there is none. */
internal fun String.closingQuote(
    from: Int,
    spelling: String,
): Int {
    var at = indexOf(spelling[0], from)
    while (at >= 0 && quoteAt(at)?.spelling != spelling) at = indexOf(spelling[0], at + 1)
    return if (at < 0) length else at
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

/**
 * A numeric reference at [at] to `"` or `'`, decimal or hex, with any leading zeros (`&#039;`,
 * `&#x00022;`), spelled as every other numeric reference to the same character is
 * ([NUMERIC_QUOTES]); null when there is none.
 */
private fun String.numericQuoteAt(at: Int): Quote? =
    NUMERIC_QUOTES.firstNotNullOfOrNull { (prefix, digits, spelling) ->
        if (regionMatches(at, prefix, 0, prefix.length, ignoreCase = true)) {
            val value = runEnd(at + prefix.length, '0')
            if (startsWith(digits, value)) Quote(spelling, value + digits.length) else null
        } else {
            null
        }
    }

/**
 * The quotes that are each their own spelling (see `maskBearer` in Redactor.kt): the characters, and
 * their named HTML entities.
 */
private val SPELLED_QUOTES = listOf("\"", "'", "&quot;", "&apos;")

/**
 * Numeric HTML references to quotes, as error pages write them: what comes before the leading zeros
 * (in any case), the digits after them, and the spelling all those for one character share.
 */
private val NUMERIC_QUOTES =
    listOf(
        Triple("&#", "34;", "&#34;"),
        Triple("&#x", "22;", "&#34;"),
        Triple("&#", "39;", "&#39;"),
        Triple("&#x", "27;", "&#39;"),
    )
