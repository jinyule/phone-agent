package dev.phoneagent.core.model.chatgpt

/**
 * What the loopback server makes of one request head ([parse]): the callback's [Query], or the
 * status it answers instead. A head is the bytes before the empty line that ends it, its lines
 * ended by CRLF (the reader refused bare CR and LF).
 */
internal sealed interface CallbackRequest {
    /** A well-formed callback request; [query] is the raw text after `?`, not yet parsed. */
    class Query(
        val query: String,
    ) : CallbackRequest

    /** Not a callback request: answered [status] (400 or 404), echoing nothing of it. */
    class Refused(
        val status: Int,
    ) : CallbackRequest

    companion object {
        /**
         * Parses [head] strictly for a server on [port]. Refused 400: a request line that is not
         * `GET <origin-form target> HTTP/1.1` in visible ASCII with single spaces; a target with
         * a fragment; `/auth/callback` without a query or with an empty one; a folded header
         * line; a field line without a token name directly before its colon or with a control
         * character in its value; `Host` missing, repeated, or not exactly `127.0.0.1:<port>`;
         * any `Transfer-Encoding`; a `Content-Length` that is repeated or not `0`. Refused 404:
         * an origin-form target with another path.
         */
        fun parse(
            head: ByteArray,
            port: Int,
        ): CallbackRequest {
            val lines = String(head, Charsets.ISO_8859_1).split(CRLF)
            val parts = lines.first().split(' ')
            val target = parts.getOrNull(1).orEmpty()
            val path = target.substringBefore('?')
            val fields = fields(lines.drop(1))
            return when {
                parts.size != REQUEST_LINE_PARTS || parts.any { !it.isVisible() } -> BAD
                parts[0] != "GET" || parts[2] != "HTTP/1.1" || !target.startsWith("/") || '#' in target -> BAD
                path != ChatGptEndpoints.CALLBACK_PATH -> NOT_FOUND
                target.length <= path.length + 1 || fields == null -> BAD
                fields.problem(port) -> BAD
                else -> Query(target.substring(path.length + 1))
            }
        }

        /** The field lines as lowercase names to their values, in order; `null` when one is malformed. */
        private fun fields(lines: List<String>): Map<String, List<String>>? {
            val fields = mutableMapOf<String, MutableList<String>>()
            for (line in lines) {
                val colon = line.indexOf(':')
                val name = line.take(maxOf(colon, 0))
                val value = line.substring(colon + 1).trim(' ', '\t')
                if (!name.isToken() || !value.isFieldValue()) return null
                fields.getOrPut(name.lowercase()) { mutableListOf() } += value
            }
            return fields
        }

        private fun Map<String, List<String>>.problem(port: Int): Boolean {
            val length = this[CONTENT_LENGTH]
            return this[HOST] != listOf("$LOOPBACK:$port") ||
                TRANSFER_ENCODING in this ||
                (length != null && length != listOf("0"))
        }
    }
}

private val BAD = CallbackRequest.Refused(BAD_REQUEST)
private val NOT_FOUND = CallbackRequest.Refused(NOT_FOUND_STATUS)

/** RFC 9110 `token`: one or more `tchar`. An empty name, or one with blanks (folding), is not. */
private fun String.isToken(): Boolean = isNotEmpty() && all { it in TCHARS }

/** Visible ASCII, at least one character. */
private fun String.isVisible(): Boolean = isNotEmpty() && all { it in VISIBLE }

/** RFC 9110 `field-value`: visible ASCII, space, tab, and `obs-text` (bytes from 0x80). */
private fun String.isFieldValue(): Boolean =
    all {
        it in VISIBLE || it == ' ' || it == '\t' || it.code >= OBS_TEXT_FIRST
    }

/** The loopback address the callback listens on: the literal, never `localhost` or IPv6. */
internal const val LOOPBACK = "127.0.0.1"

internal const val BAD_REQUEST = 400
internal const val NOT_FOUND_STATUS = 404
private const val CRLF = "\r\n"
private const val REQUEST_LINE_PARTS = 3
private const val HOST = "host"
private const val CONTENT_LENGTH = "content-length"
private const val TRANSFER_ENCODING = "transfer-encoding"
private const val TCHAR_SYMBOLS = "!#$%&'*+-.^_`|~"
private const val OBS_TEXT_FIRST = 0x80

/** Visible ASCII: `!` to `~`. */
private val VISIBLE: Set<Char> = ('!'..'~').toSet()

/** RFC 9110 `tchar`. */
private val TCHARS: Set<Char> = (('a'..'z') + ('A'..'Z') + ('0'..'9') + TCHAR_SYMBOLS.toList()).toSet()
