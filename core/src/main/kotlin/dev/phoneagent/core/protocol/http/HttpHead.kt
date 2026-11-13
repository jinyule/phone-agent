package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.protocol.JsonRpc
import dev.phoneagent.core.protocol.JsonRpcError

/** What reading a request head gave. */
internal sealed interface HeadRead {
    /** The head, without its final empty line. */
    class Bytes(
        val bytes: ByteArray,
    ) : HeadRead
}

/** What reading a request body gave. */
internal sealed interface BodyRead {
    /** The body. */
    class Bytes(
        val bytes: ByteArray,
    ) : BodyRead
}

/** What parsing a head gave: an [HttpHead] or a [Refusal]. */
internal sealed interface HeadParse

/** What the checks before the body decided: [Admitted] or a [Refusal]. */
internal sealed interface Admission

/**
 * The request may go on: its body has [length] bytes.
 *
 * @property length the `Content-Length`.
 */
internal class Admitted(
    val length: Int,
) : Admission

/** The connection ended (or idled out) before a request began or completed: nobody to answer. */
internal data object Gone : HeadRead, BodyRead

/**
 * The request is answered [status] with [headers], then the connection closes.
 *
 * @property status the HTTP status.
 * @property headers extra headers, such as `Allow` or `WWW-Authenticate`.
 * @property json the body, a JSON-RPC error without an id; `null` (most refusals) for none.
 */
internal class Refusal(
    val status: Int,
    vararg val headers: Pair<String, String>,
    val json: String? = null,
) : HeadRead,
    BodyRead,
    HeadParse,
    Admission

/**
 * A parsed request head (RFC 9112 §2–5, strictly): the request line `METHOD SP target SP HTTP/1.1`
 * and the header fields, names lowercased, values without surrounding blanks.
 *
 * @property method the method, case-sensitive.
 * @property target the request target as sent.
 */
internal class HttpHead(
    val method: String,
    val target: String,
    private val fields: Map<String, List<String>>,
) : HeadParse {
    /** The values of field [name] (lowercase), one per field line, in order. */
    fun values(name: String): List<String> = fields[name].orEmpty()

    /** Field [name]'s lines combined as one list value (RFC 9110 §5.3), `null` when absent. */
    fun joined(name: String): String? = fields[name]?.joinToString(", ")

    companion object {
        /**
         * Parses [head], whose lines all end in CRLF (the reader refused bare CR and LF). Refused
         * 400: a request line that is not three parts with a token method and a visible target; an
         * obsolete line folding; a field line without a token name directly before its colon; a
         * value with anything but visible ASCII, space and tab, whose 400 carries the JSON-RPC
         * `HeaderMismatch` error [INVALID_VALUE] (Streamable HTTP 2026-07-28 §Server Validation:
         * a header value with invalid characters). 505: another HTTP version. 431: more than
         * [ToolServerConfig.MAX_HEADERS] field lines. Linear, no regular expressions.
         */
        fun parse(head: ByteArray): HeadParse {
            val lines = String(head, Charsets.ISO_8859_1).split(CRLF)
            val parts = lines.first().split(' ')
            val fields = lines.drop(1)
            return when {
                parts.size != REQUEST_LINE_PARTS || !parts[0].isToken() || !parts[1].isVisible() -> Refusal(BAD_REQUEST)
                parts[2] != VERSION -> Refusal(if (parts[2].startsWith(HTTP)) VERSION_NOT_SUPPORTED else BAD_REQUEST)
                fields.size > ToolServerConfig.MAX_HEADERS -> Refusal(HEADERS_TOO_LARGE)
                else -> fields(parts[0], parts[1], fields)
            }
        }

        private fun fields(
            method: String,
            target: String,
            lines: List<String>,
        ): HeadParse {
            val fields = mutableMapOf<String, MutableList<String>>()
            for (line in lines) {
                val colon = line.indexOf(':')
                val name = line.take(maxOf(colon, 0))
                val value = line.substring(colon + 1).trim(' ', '\t')
                val refusal =
                    when {
                        !name.isToken() -> Refusal(BAD_REQUEST)
                        !value.isFieldValue() -> INVALID_VALUE
                        else -> null
                    }
                if (refusal != null) return refusal
                fields.getOrPut(name.lowercase()) { mutableListOf() } += value
            }
            return HttpHead(method, target, fields)
        }

        /** RFC 9110 `token`: one or more `tchar`. An empty name, or one with blanks (folding), is not. */
        private fun String.isToken(): Boolean = isNotEmpty() && all { CLASSES[it.code].toInt() and TOKEN != 0 }

        private fun String.isVisible(): Boolean = isNotEmpty() && all { CLASSES[it.code].toInt() and VISIBLE != 0 }

        private fun String.isFieldValue(): Boolean = all { CLASSES[it.code].toInt() and FIELD != 0 }
    }
}

/** A field value with a character no header may hold: 400 with a fixed `HeaderMismatch`, no id (none was read). */
internal val INVALID_VALUE: Refusal =
    Refusal(BAD_REQUEST, json = JsonRpc.error(null, JsonRpcError(JsonRpcError.HEADER_MISMATCH, INVALID_VALUE_MESSAGE)))

private const val INVALID_VALUE_MESSAGE = "Header mismatch: a header value has a character no header may hold"

/** The classes of each ISO-8859-1 character (a head decodes to nothing else), as [TOKEN] and so on. */
private val CLASSES = ByteArray(LATIN_1) { classify(it) }

private fun classify(code: Int): Byte {
    val visible = code in VISIBLE_FIRST..VISIBLE_LAST
    val letterOrDigit = code.toChar().let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    var classes = 0
    if (visible) classes = classes or VISIBLE or FIELD
    if (visible && (letterOrDigit || code.toChar() in TCHAR_SYMBOLS)) classes = classes or TOKEN
    if (code == SPACE || code == TAB) classes = classes or FIELD
    return classes.toByte()
}

private const val TOKEN = 1
private const val VISIBLE = 2
private const val FIELD = 4
private const val LATIN_1 = 256
private const val VISIBLE_FIRST = 0x21
private const val VISIBLE_LAST = 0x7E
private const val SPACE = 0x20
private const val TAB = 0x09
private const val CRLF = "\r\n"
private const val VERSION = "HTTP/1.1"
private const val HTTP = "HTTP/"
private const val REQUEST_LINE_PARTS = 3
private const val TCHAR_SYMBOLS = "!#$%&'*+-.^_`|~"
