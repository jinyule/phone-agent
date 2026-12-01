package dev.phoneagent.eval.architecture

/**
 * [source] with each comment replaced by one space, as Kotlin's lexer reads it: a line comment up to
 * the end of the line, a block comment up to the mark that closes it, block comments nested. A
 * comment mark in a string, a character literal or a backticked name starts no comment; the code in
 * a string template's `${…}` is code again, its comments included. A raw string ends at the last
 * three of a run of quotes. Anything left open runs to the end of [source].
 */
internal fun withoutComments(source: String): String = Uncommenter(source).code()

private class Uncommenter(
    private val source: String,
) {
    private val out = StringBuilder(source.length)
    private var at = 0

    fun code(): String {
        code(inTemplate = false)
        return out.toString()
    }

    /** Code up to the end of [source], or [inTemplate] up to the `}` that closes the template. */
    private fun code(inTemplate: Boolean) {
        var depth = 0
        while (at < source.length && !(inTemplate && closesTemplate(depth))) {
            when {
                source.startsWith("//", at) -> {
                    comment(source.indexOf('\n', at).takeIf { it >= 0 } ?: source.length)
                }

                source.startsWith("/*", at) -> {
                    comment(blockCommentEnd())
                }

                source[at] == '"' -> {
                    string()
                }

                source[at] == '\'' || source[at] == '`' -> {
                    quoted(source[at])
                }

                else -> {
                    depth += braceStep(source[at])
                    copy(1)
                }
            }
        }
    }

    private fun closesTemplate(depth: Int): Boolean = depth == 0 && source[at] == '}'

    /** A string from its opening quote to its closing one, templates read as code. */
    private fun string() {
        val raw = source.startsWith(RAW_QUOTE, at)
        copy(if (raw) RAW_QUOTE.length else 1)
        while (at < source.length && !source.startsWith(if (raw) RAW_QUOTE else "\"", at)) {
            when {
                source.startsWith("\${", at) -> template()
                !raw && source[at] == '\\' -> copy(2)
                else -> copy(1)
            }
        }
        if (raw) {
            while (source.startsWith("\"$RAW_QUOTE", at)) copy(1)
            copy(RAW_QUOTE.length)
        } else {
            copy(1)
        }
    }

    private fun template() {
        copy(2)
        code(inTemplate = true)
        copy(1)
    }

    /** A character literal or a backticked name, up to [quote] again. */
    private fun quoted(quote: Char) {
        copy(1)
        while (at < source.length && source[at] != quote) copy(if (source[at] == '\\') 2 else 1)
        copy(1)
    }

    /** Where the block comment at [at] ends: just after the mark that closes it. */
    private fun blockCommentEnd(): Int {
        var depth = 0
        var end = at
        do {
            when {
                source.startsWith("/*", end) -> {
                    depth++
                    end += 2
                }

                source.startsWith("*/", end) -> {
                    depth--
                    end += 2
                }

                else -> {
                    end++
                }
            }
        } while (depth > 0 && end < source.length)
        return minOf(end, source.length)
    }

    private fun comment(end: Int) {
        out.append(' ')
        at = end
    }

    private fun copy(count: Int) {
        val end = minOf(at + count, source.length)
        out.append(source, at, end)
        at = end
    }
}

private fun braceStep(char: Char): Int =
    when (char) {
        '{' -> 1
        '}' -> -1
        else -> 0
    }

private const val RAW_QUOTE = "\"\"\""
