package dev.phoneagent.core.model.chatgpt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * [bytes] as a JSON object, read strictly: at most [MAX_JSON_BYTES], counted before decoding; UTF-8
 * without a byte-order mark or a malformed sequence; RFC 8259 syntax, nothing before or after the
 * object but blanks; no member name twice in any object (after unescaping); no unpaired surrogate
 * escape; at most [MAX_JSON_DEPTH] nested objects and arrays. `null` when any of that fails.
 * Neither kotlinx (keeps the last duplicate, takes `NaN` and raw control characters) nor nimbus
 * (keeps nested duplicates, skips a byte-order mark) checks all of it.
 */
internal fun strictObject(bytes: ByteArray): JsonObject? {
    val text = if (bytes.size <= MAX_JSON_BYTES) strictUtf8(bytes) else null
    return if (text != null && StrictJson(text).valid()) parsed(text) else null
}

/** [element]'s content when it is a JSON string, else `null`. */
internal fun jsonString(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * [element]'s value when it is a JSON number written as an integer, without fraction or exponent,
 * that fits a [Long]; else `null`.
 */
internal fun jsonInteger(element: JsonElement?): Long? {
    val primitive = element as? JsonPrimitive
    return if (primitive == null || primitive.isString ||
        !INTEGER.matches(primitive.content)
    ) {
        null
    } else {
        primitive.content.toLongOrNull()
    }
}

/** [bytes] as UTF-8, or `null` when they are not well-formed UTF-8. */
internal fun strictUtf8(bytes: ByteArray): String? =
    try {
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (ignoredMalformed: CharacterCodingException) {
        // Not UTF-8: nothing to read, and the bytes are the server's.
        null
    }

private fun parsed(text: String): JsonObject? =
    try {
        Json.parseToJsonElement(text).jsonObject
    } catch (ignoredDifference: IllegalArgumentException) {
        // StrictJson accepts less than kotlinx does; a difference still ends here, not past the boundary.
        null
    }

/** The deepest nesting of objects and arrays [strictObject] reads. */
internal const val MAX_JSON_DEPTH: Int = 16

/**
 * The most bytes [strictObject] reads: no fewer than a sign-in response body may have
 * ([MAX_AUTH_BODY]) or a stored record ([MAX_SESSION_RECORD_BYTES]).
 */
internal const val MAX_JSON_BYTES: Int = 64 * 1024

/** A recursive-descent check of one JSON text: [valid] tells whether it is an object and nothing else. */
internal class StrictJson(
    text: String,
) {
    private val cursor = Cursor(text)

    fun valid(): Boolean =
        try {
            cursor.blanks()
            expect(cursor.current == '{')
            value(0)
            cursor.blanks()
            cursor.atEnd
        } catch (ignoredMalformed: Malformed) {
            // Where it went wrong is not reported: the text is the server's.
            false
        }

    private fun value(depth: Int) {
        when (cursor.current) {
            '{' -> members(nested(depth))
            '[' -> elements(nested(depth))
            '"' -> cursor.string()
            't' -> cursor.word("true")
            'f' -> cursor.word("false")
            'n' -> cursor.word("null")
            else -> cursor.number()
        }
    }

    private fun nested(depth: Int): Int {
        expect(depth < MAX_JSON_DEPTH)
        cursor.at += 1
        cursor.blanks()
        return depth + 1
    }

    private fun members(depth: Int) {
        val names = HashSet<String>()
        var more = cursor.current != '}'
        while (more) {
            expect(cursor.current == '"')
            expect(names.add(cursor.string()))
            cursor.blanks()
            cursor.consume(':')
            cursor.blanks()
            value(depth)
            more = separated('}')
        }
        cursor.at += 1
    }

    private fun elements(depth: Int) {
        var more = cursor.current != ']'
        while (more) {
            value(depth)
            more = separated(']')
        }
        cursor.at += 1
    }

    /** After a member or element: `true` past a comma (another follows), `false` at [close]. */
    private fun separated(close: Char): Boolean {
        cursor.blanks()
        val comma = cursor.current == ','
        expect(comma || cursor.current == close)
        if (comma) {
            cursor.at += 1
            cursor.blanks()
        }
        return comma
    }
}

/** A position in [text] and the scalars read from it; anything unexpected throws [Malformed]. */
private class Cursor(
    private val text: String,
) {
    var at = 0

    /** The character at [at], `null` past the end. */
    val current: Char? get() = text.getOrNull(at)

    val atEnd: Boolean get() = at == text.length

    /** A string from its opening quote; its unescaped value. */
    fun string(): String =
        buildString {
            at += 1
            var c = next()
            while (c != '"') {
                expect(c >= ' ')
                if (c == '\\') escape() else append(c)
                c = next()
            }
        }

    private fun StringBuilder.escape() {
        val c = next()
        val simple = SIMPLE_ESCAPES[c]
        if (simple != null) {
            append(simple)
        } else {
            expect(c == 'u')
            val unit = hex()
            when {
                unit.isHighSurrogate() -> append(unit).append(lowSurrogate())
                unit.isLowSurrogate() -> throw Malformed()
                else -> append(unit)
            }
        }
    }

    private fun lowSurrogate(): Char {
        consume('\\')
        consume('u')
        return hex().also { expect(it.isLowSurrogate()) }
    }

    private fun hex(): Char {
        var unit = 0
        repeat(HEX_DIGITS) {
            val digit = asciiHexDigit(next())
            expect(digit >= 0)
            unit = unit * HEX_RADIX + digit
        }
        return unit.toChar()
    }

    /** `-? (0 | [1-9][0-9]*) (.[0-9]+)? ([eE][+-]?[0-9]+)?` */
    fun number() {
        if (current == '-') at += 1
        if (current == '0') at += 1 else digits()
        if (current == '.') {
            at += 1
            digits()
        }
        if (current == 'e' || current == 'E') {
            at += 1
            if (current == '+' || current == '-') at += 1
            digits()
        }
    }

    private fun digits() {
        val start = at
        while (current?.isAsciiDigit() == true) at += 1
        expect(at > start)
    }

    fun word(literal: String) {
        expect(text.startsWith(literal, at))
        at += literal.length
    }

    fun blanks() {
        while (current?.let { it in BLANKS } == true) at += 1
    }

    fun consume(c: Char) {
        expect(next() == c)
    }

    private fun next(): Char {
        expect(at < text.length)
        return text[at++]
    }
}

private fun expect(condition: Boolean) {
    if (!condition) throw Malformed()
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

/**
 * The value of [c] as a hex digit, or -1: only ASCII `0-9`, `a-f` and `A-F` are digits (other
 * scripts' digits and fullwidth letters, which [Character.digit] takes, are not).
 */
internal fun asciiHexDigit(c: Char): Int =
    when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + DECIMAL_DIGITS
        in 'A'..'F' -> c - 'A' + DECIMAL_DIGITS
        else -> -1
    }

/** Thrown inside [StrictJson] and [Cursor] at the first thing that is not strict JSON. */
private class Malformed : Exception()

private val INTEGER = Regex("-?(0|[1-9][0-9]*)")
private const val BLANKS = " \t\n\r"
private const val HEX_DIGITS = 4
private const val HEX_RADIX = 16
private const val DECIMAL_DIGITS = 10

private val SIMPLE_ESCAPES =
    mapOf('"' to '"', '\\' to '\\', '/' to '/', 'b' to '\b', 'f' to '\u000C', 'n' to '\n', 'r' to '\r', 't' to '\t')
