package dev.phoneagent.core.protocol.http

internal const val OK = 200
internal const val ACCEPTED = 202
internal const val BAD_REQUEST = 400
internal const val UNAUTHORIZED = 401
internal const val FORBIDDEN = 403
internal const val NOT_FOUND = 404
internal const val METHOD_NOT_ALLOWED = 405
internal const val REQUEST_TIMEOUT = 408
internal const val LENGTH_REQUIRED = 411
internal const val CONTENT_TOO_LARGE = 413
internal const val UNSUPPORTED_MEDIA_TYPE = 415
internal const val TOO_MANY_REQUESTS = 429
internal const val HEADERS_TOO_LARGE = 431
internal const val SERVICE_UNAVAILABLE = 503
internal const val VERSION_NOT_SUPPORTED = 505

/**
 * The bytes of the responses the server writes: HTTP/1.1, every header ASCII, nothing taken from
 * the request but what the caller passes. Each response has a `Content-Length` but the event
 * stream, which ends with the connection.
 */
internal object Responses {
    private val REASONS =
        mapOf(
            OK to "OK",
            ACCEPTED to "Accepted",
            BAD_REQUEST to "Bad Request",
            UNAUTHORIZED to "Unauthorized",
            FORBIDDEN to "Forbidden",
            NOT_FOUND to "Not Found",
            METHOD_NOT_ALLOWED to "Method Not Allowed",
            REQUEST_TIMEOUT to "Request Timeout",
            LENGTH_REQUIRED to "Length Required",
            CONTENT_TOO_LARGE to "Content Too Large",
            UNSUPPORTED_MEDIA_TYPE to "Unsupported Media Type",
            TOO_MANY_REQUESTS to "Too Many Requests",
            HEADERS_TOO_LARGE to "Request Header Fields Too Large",
            SERVICE_UNAVAILABLE to "Service Unavailable",
            VERSION_NOT_SUPPORTED to "HTTP Version Not Supported",
        )

    /** `100 Continue`, for a client that waits for it before sending its body. */
    val CONTINUE: ByteArray = "HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII)

    /** The head of a `tools/call` answer: an event stream that the connection's end ends. */
    val STREAM: ByteArray =
        head(
            OK,
            listOf(
                "Content-Type" to "text/event-stream",
                "Cache-Control" to "no-cache",
                "X-Accel-Buffering" to "no",
                "Connection" to "close",
            ),
        ).toByteArray(Charsets.US_ASCII)

    /** [refusal], with its JSON body if it has one; the connection closes after it. */
    fun refusal(refusal: Refusal): ByteArray {
        val json = refusal.json
        val body = json.orEmpty().toByteArray(Charsets.UTF_8)
        val type = if (json == null) emptyList() else listOf(JSON)
        val headers = refusal.headers.toList() + type + ("Content-Length" to "${body.size}") + CLOSE
        return head(refusal.status, headers).toByteArray(Charsets.US_ASCII) + body
    }

    /** A JSON-RPC [json] answer with [status]; `Connection: close` when [close]. */
    fun json(
        status: Int,
        json: String,
        close: Boolean,
    ): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        val headers = listOf(JSON, "Content-Length" to "${body.size}") + listOfNotNull(CLOSE.takeIf { close })
        return head(status, headers).toByteArray(Charsets.US_ASCII) + body
    }

    /** `202 Accepted` without a body; `Connection: close` when [close]. */
    fun accepted(close: Boolean): ByteArray =
        head(ACCEPTED, listOfNotNull(EMPTY, CLOSE.takeIf { close })).toByteArray(Charsets.US_ASCII)

    /** One event of the stream carrying JSON-RPC message [json]. */
    fun event(json: String): ByteArray = "event: message\ndata: $json\n\n".toByteArray(Charsets.UTF_8)

    /** A comment line: keeps the stream (and the proxies on its way) from timing out. */
    val KEEP_ALIVE: ByteArray = ":\n\n".toByteArray(Charsets.US_ASCII)

    private val EMPTY = "Content-Length" to "0"
    private val JSON = "Content-Type" to "application/json"
    private val CLOSE = "Connection" to "close"

    private fun head(
        status: Int,
        headers: List<Pair<String, String>>,
    ): String =
        buildString {
            append("HTTP/1.1 ")
                .append(status)
                .append(' ')
                .append(REASONS.getValue(status))
                .append("\r\n")
            for ((name, value) in headers) append(name).append(": ").append(value).append("\r\n")
            append("\r\n")
        }
}
