package dev.phoneagent.buildlogic

/** A token of Kotlin source on [line] (1-based), as [KotlinTokens] splits it. */
sealed interface KotlinToken {
    val line: Int

    /** A string literal, its escapes decoded, its templates kept as [parts]. */
    data class Text(
        val parts: List<TextPart>,
        override val line: Int,
    ) : KotlinToken

    /**
     * An identifier or a number, [text] without the backticks it may be written in; [backticked]
     * when it is, which makes it a name whatever its text (`` `2` ``, `` `fun` ``).
     */
    data class Word(
        val text: String,
        override val line: Int,
        val backticked: Boolean = false,
    ) : KotlinToken

    /** One punctuation character. */
    data class Mark(
        val char: Char,
        override val line: Int,
    ) : KotlinToken
}

/** A piece of a string literal. */
sealed interface TextPart {
    /** Characters as the string holds them, escapes decoded. */
    data class Chars(
        val text: String,
    ) : TextPart

    /** `$name` or `${…}`: the tokens of the template expression. */
    data class Template(
        val tokens: List<KotlinToken>,
    ) : TextPart
}

/**
 * Splits Kotlin source into [KotlinToken]s: string literals (plain and raw, templates kept apart),
 * identifiers and numbers, and single punctuation characters; a char literal is a one-character
 * string. Comments and whitespace are dropped, so text in a comment is never taken for code.
 */
object KotlinTokens {
    /** Tokens of [source]; throws [IllegalArgumentException] naming the line of an unterminated literal or comment. */
    fun of(source: String): List<KotlinToken> = Lexer(source).tokens(closer = null)

    private class Lexer(
        private val src: String,
    ) {
        private var at = 0
        private var line = 1

        /** Tokens up to [closer] at depth 0 (consumed), or to the end when [closer] is `null`. */
        fun tokens(closer: Char?): List<KotlinToken> {
            val out = mutableListOf<KotlinToken>()
            var depth = 0
            while (true) {
                skipSpaceAndComments()
                if (at >= src.length) {
                    require(closer == null) { "unterminated string template at line $line" }
                    return out
                }
                val c = src[at]
                when {
                    c == closer && depth == 0 -> {
                        at++
                        return out
                    }

                    src.startsWith("\"\"\"", at) -> {
                        out += raw()
                    }

                    c == '"' -> {
                        out += plain()
                    }

                    c == '\'' -> {
                        out += char()
                    }

                    c == '`' -> {
                        out += backticked()
                    }

                    c.isLetterOrDigit() || c == '_' -> {
                        out += word()
                    }

                    else -> {
                        if (c == '{') depth++
                        if (c == '}') depth--
                        out += KotlinToken.Mark(c, line)
                        at++
                    }
                }
            }
        }

        private fun skipSpaceAndComments() {
            while (at < src.length) {
                when {
                    src[at] == '\n' -> {
                        line++
                        at++
                    }

                    src[at].isWhitespace() -> {
                        at++
                    }

                    src.startsWith("//", at) -> {
                        at = src.indexOf('\n', at).let { if (it < 0) src.length else it }
                    }

                    src.startsWith("/*", at) -> {
                        blockComment()
                    }

                    else -> {
                        return
                    }
                }
            }
        }

        /** Kotlin block comments nest. */
        private fun blockComment() {
            val start = line
            var depth = 0
            while (at < src.length) {
                when {
                    src.startsWith("/*", at) -> {
                        depth++
                        at += 2
                    }

                    src.startsWith("*/", at) -> {
                        depth--
                        at += 2
                        if (depth == 0) return
                    }

                    else -> {
                        if (src[at] == '\n') line++
                        at++
                    }
                }
            }
            throw IllegalArgumentException("unterminated /* comment at line $start")
        }

        private fun word(): KotlinToken.Word {
            val start = at
            while (at < src.length && (src[at].isLetterOrDigit() || src[at] == '_')) at++
            return KotlinToken.Word(src.substring(start, at), line)
        }

        private fun backticked(): KotlinToken.Word {
            val close = src.indexOf('`', at + 1)
            require(close > at && '\n' !in src.substring(at, close)) { "unterminated `name` at line $line" }
            val word = KotlinToken.Word(src.substring(at + 1, close), line, backticked = true)
            at = close + 1
            return word
        }

        /** A char literal, as the one-character string it adds to a string it is concatenated with. */
        private fun char(): KotlinToken.Text {
            val start = line
            at++
            require(at < src.length && src[at] != '\n') { "unterminated char literal at line $start" }
            val c = if (src[at] == '\\') escape() else src[at++]
            require(at < src.length && src[at] == '\'') { "unterminated char literal at line $start" }
            at++
            return KotlinToken.Text(listOf(TextPart.Chars(c.toString())), start)
        }

        /** A `"…"` string: escapes decoded, templates apart. */
        private fun plain(): KotlinToken.Text {
            val start = line
            at++
            val parts = mutableListOf<TextPart>()
            val chars = StringBuilder()
            while (true) {
                require(at < src.length && src[at] != '\n') { "unterminated string at line $start" }
                val c = src[at]
                when {
                    c == '"' -> {
                        at++
                        break
                    }

                    c == '\\' -> {
                        chars.append(escape())
                    }

                    c == '$' && templateAt(at) -> {
                        flush(chars, parts)
                        parts += template()
                    }

                    else -> {
                        chars.append(c)
                        at++
                    }
                }
            }
            flush(chars, parts)
            return KotlinToken.Text(parts, start)
        }

        /** A `"""…"""` string: no escapes; it ends at the last three quotes of a run. */
        private fun raw(): KotlinToken.Text {
            val start = line
            at += 3
            val parts = mutableListOf<TextPart>()
            val chars = StringBuilder()
            while (true) {
                require(at < src.length) { "unterminated raw string at line $start" }
                val c = src[at]
                when {
                    src.startsWith("\"\"\"", at) -> {
                        var end = at + 3
                        while (end < src.length && src[end] == '"') end++
                        repeat(end - at - 3) { chars.append('"') }
                        at = end
                        break
                    }

                    c == '$' && templateAt(at) -> {
                        flush(chars, parts)
                        parts += template()
                    }

                    else -> {
                        if (c == '\n') line++
                        chars.append(c)
                        at++
                    }
                }
            }
            flush(chars, parts)
            return KotlinToken.Text(parts, start)
        }

        private fun templateAt(i: Int): Boolean =
            i + 1 < src.length && (src[i + 1] == '{' || src[i + 1].isLetter() || src[i + 1] == '_')

        private fun template(): TextPart.Template {
            at++
            return if (src[at] == '{') {
                at++
                TextPart.Template(tokens(closer = '}'))
            } else {
                TextPart.Template(listOf(word()))
            }
        }

        /** The character a `\` escape in a plain string stands for. */
        private fun escape(): Char {
            require(at + 1 < src.length) { "unterminated escape at line $line" }
            val code = src[at + 1]
            at += 2
            return when (code) {
                't' -> '\t'
                'b' -> '\b'
                'n' -> '\n'
                'r' -> '\r'
                '\'', '"', '\\', '$' -> code
                'u' -> unicodeEscape()
                else -> throw IllegalArgumentException("unknown escape at line $line")
            }
        }

        private fun unicodeEscape(): Char {
            val hex = src.substring(at, minOf(src.length, at + UNICODE_DIGITS))
            require(hex.length == UNICODE_DIGITS && hex.all { it.isHexDigit() }) { "bad unicode escape at line $line" }
            at += UNICODE_DIGITS
            return hex.toInt(HEX).toChar()
        }

        private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        private fun flush(
            chars: StringBuilder,
            parts: MutableList<TextPart>,
        ) {
            if (chars.isNotEmpty()) parts += TextPart.Chars(chars.toString())
            chars.setLength(0)
        }
    }

    private const val UNICODE_DIGITS = 4
    private const val HEX = 16
}
