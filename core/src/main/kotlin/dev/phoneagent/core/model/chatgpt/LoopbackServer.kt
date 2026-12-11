package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The page the browser shows once the callback came: fixed text from the app's resources (the
 * app is the only one with localized strings). It says the result was received and to go back to
 * the app, not that sign-in succeeded: the code is not exchanged yet. Rendered as escaped text,
 * nothing else on the page.
 *
 * @property title the page title, 1..[MAX_TEXT] characters, not blank.
 * @property message the one paragraph, 1..[MAX_TEXT] characters, not blank.
 */
public class CallbackPage(
    public val title: String,
    public val message: String,
) {
    init {
        require(title.isNotBlank() && title.length <= MAX_TEXT) { "title must be 1..$MAX_TEXT characters, not blank" }
        require(message.isNotBlank() && message.length <= MAX_TEXT) {
            "message must be 1..$MAX_TEXT characters, not blank"
        }
    }

    /** Limits of the page. */
    public companion object {
        /** The longest [title] or [message]. */
        public const val MAX_TEXT: Int = 500
    }
}

/** One accepted connection of the callback server. */
internal interface CallbackConnection {
    /**
     * Reads at most [length] bytes into [into] at [offset], waiting at most [timeout]: how many
     * came, 0 when none came in time, -1 once the stream ended or failed.
     */
    suspend fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
        timeout: Duration,
    ): Int

    /** Writes [bytes] out; `false` when the connection failed. */
    suspend fun write(bytes: ByteArray): Boolean

    /** Closes the connection; a blocked read or write ends. */
    fun close()
}

/** The listening side of the callback server, bound to 127.0.0.1. */
internal interface CallbackListener {
    /** The bound port: the only part of the redirect URI that changes between attempts. */
    val port: Int

    /** The next connection, or `null` when none came within [timeout]. */
    suspend fun accept(timeout: Duration): CallbackConnection?

    /** Stops listening and closes every connection it accepted; a blocked accept ends. */
    fun close()
}

/**
 * How long an attempt and each of its connections may take, from when each starts, and how many
 * connections are served at a time (1..[MAX_LOOPBACK_CONNECTIONS]).
 */
internal class LoopbackLimits(
    val attempt: Duration = 10.minutes,
    val connection: Duration = 10.seconds,
    val connections: Int = 4,
) {
    init {
        require(attempt.isPositive() && connection.isPositive()) { "loopback limits must be positive" }
        require(connections in 1..MAX_LOOPBACK_CONNECTIONS) {
            "1..$MAX_LOOPBACK_CONNECTIONS connections may be served at a time"
        }
    }
}

/** How an attempt's wait for the callback ended. */
internal sealed interface CallbackOutcome {
    /** The callback that ends the attempt. */
    class Answered(
        val result: CallbackResult,
    ) : CallbackOutcome

    /** The attempt's time ran out first. */
    data object Expired : CallbackOutcome
}

/**
 * The loopback callback server of one attempt (RFC 8252 §7.3): serves up to
 * [LoopbackLimits.connections] connections of [listener] at a time, so idle ones (a browser's
 * preconnects) do not hold up the callback, until one brings a well-formed callback that
 * [expected] takes (the attempt's state, a fitting client id). The first such callback, a code or
 * an OAuth error, is the outcome and the only request answered with [page]; the attempt ends once
 * that answer is written or its connection's time is up. Every other request is answered 400 or
 * 404 ([CallbackRequest]) and the server goes on waiting; a request it cannot read within its
 * deadline is closed unanswered.
 *
 * Deadlines are absolute on [time]: the attempt has [LoopbackLimits.attempt] from construction
 * (opening the browser takes from it too: [left]), each connection [LoopbackLimits.connection]
 * from its accept (however its bytes trickle in, and its answer is written), and never past the
 * attempt's end; a head read only as its connection's time is up is not answered. A callback
 * counts once it is read and checked, whether or not its answer gets through in time. Whether
 * [await] returns, fails or is cancelled, the listener and every connection it accepted are closed.
 */
internal class LoopbackServer(
    private val listener: CallbackListener,
    private val expected: CallbackExpectation,
    private val page: CallbackPage,
    private val time: TimeSource.WithComparableMarks,
    private val limits: LoopbackLimits = LoopbackLimits(),
) {
    private val end: ComparableTimeMark = time.markNow() + limits.attempt

    /** The callback that ends the attempt, taken by the first connection that brings one. */
    private val callback = AtomicReference<CallbackOutcome.Answered?>(null)

    /** Completed once the callback's answer is written, or its connection's time is up. */
    private val delivered = CompletableDeferred<Unit>()

    /** The exact redirect URI of this attempt, for the authorization request and the code exchange. */
    val redirectUri: String = "http://$LOOPBACK:${listener.port}${ChatGptEndpoints.CALLBACK_PATH}"

    /** What is left of the attempt's time; not positive once it is up. */
    fun left(): Duration = end - time.markNow()

    /** Waits for the callback ([LoopbackServer]); closes everything before it returns. */
    suspend fun await(): CallbackOutcome =
        try {
            answered()
        } finally {
            listener.close()
        }

    private suspend fun answered(): CallbackOutcome {
        coroutineScope {
            val serving = launch { serveAll() }
            withTimeoutOrNull(left()) { delivered.await() }
            serving.cancel()
        }
        return callback.get() ?: CallbackOutcome.Expired
    }

    /**
     * Accepts connections while the attempt has time and serves up to [LoopbackLimits.connections]
     * at a time; returns once those it accepted are served, unless cancelled first.
     */
    private suspend fun serveAll() {
        coroutineScope {
            val slots = Semaphore(limits.connections)
            while (left().isPositive()) {
                slots.acquire()
                val connection = listener.accept(left())
                if (connection == null) {
                    slots.release()
                } else {
                    // Taken here: its time runs from the accept, not from when it is served.
                    val until = minOf(time.markNow() + limits.connection, end)
                    launch {
                        try {
                            served(connection, until)
                        } finally {
                            slots.release()
                        }
                    }
                }
            }
        }
    }

    /** Serves [connection] by [until] and closes it. */
    private suspend fun served(
        connection: CallbackConnection,
        until: ComparableTimeMark,
    ) {
        try {
            serve(connection, until)
        } finally {
            connection.close()
        }
    }

    private suspend fun serve(
        connection: CallbackConnection,
        until: ComparableTimeMark,
    ) {
        val read = HeadReader(connection, time).read(until)
        // A head read only as the deadline passed came too late: nobody is answered, nothing taken.
        val head = if (until.hasPassedNow()) HeadRead.Gone else read
        val status =
            when (head) {
                is HeadRead.Head -> answer(CallbackRequest.parse(head.bytes, listener.port))
                is HeadRead.Refused -> BAD_REQUEST
                is HeadRead.Gone -> null
            }
        if (status != null) {
            val bytes = response(status, page)
            // Within the connection's deadline too; the outcome does not depend on it.
            withTimeoutOrNull(until - time.markNow()) { connection.write(bytes) }
        }
        if (status == OK) delivered.complete(Unit)
    }

    /** The status [request] is answered with: [OK] only for the first callback, which it takes. */
    private fun answer(request: CallbackRequest): Int =
        when (request) {
            is CallbackRequest.Refused -> {
                request.status
            }

            is CallbackRequest.Query -> {
                val result = CallbackParams.parse(request.query)?.let(expected::check)
                val taken = result != null && callback.compareAndSet(null, CallbackOutcome.Answered(result))
                if (taken) OK else BAD_REQUEST
            }
        }
}

/** What reading a request head gave. */
internal sealed interface HeadRead {
    /** The head, without the empty line that ends it. */
    class Head(
        val bytes: ByteArray,
    ) : HeadRead

    /** Not a head: too long, or a bare CR or LF. Answered 400. */
    data object Refused : HeadRead

    /** The stream ended or the deadline passed before the head did: nobody to answer. */
    data object Gone : HeadRead
}

/**
 * Reads one request head from [connection] before a deadline on [time]: at most
 * [MAX_HEAD_BYTES] including the empty line that ends it, every line ended by CRLF.
 */
internal class HeadReader(
    private val connection: CallbackConnection,
    private val time: TimeSource.WithComparableMarks,
) {
    private val buffer = ByteArray(MAX_HEAD_BYTES)
    private var end = 0

    /** The head, or why there is none, by [until]. */
    suspend fun read(until: ComparableTimeMark): HeadRead {
        var scanned = 0
        var found: HeadRead? = null
        while (found == null) {
            found = scan(scanned)
            scanned = end
            if (found == null) found = more(until)
        }
        return found
    }

    /** Scans the bytes from [from]: the head when it is complete, a refusal, else `null`. */
    private fun scan(from: Int): HeadRead? {
        var found: HeadRead? = null
        var i = from
        while (found == null && i < end) {
            val lf = buffer[i] == LF
            val afterCr = i > 0 && buffer[i - 1] == CR
            found =
                when {
                    lf != afterCr -> {
                        HeadRead.Refused
                    }

                    lf && i >= HEAD_END - 1 && buffer[i - 2] == LF -> {
                        HeadRead.Head(
                            buffer.copyOfRange(
                                0,
                                i + 1 - HEAD_END,
                            ),
                        )
                    }

                    else -> {
                        null
                    }
                }
            i += 1
        }
        return found
    }

    /** Reads more before [until]: `null` when the head may still come, else why it ends here. */
    private suspend fun more(until: ComparableTimeMark): HeadRead? {
        val left = until - time.markNow()
        return when {
            end == buffer.size -> {
                HeadRead.Refused
            }

            !left.isPositive() -> {
                HeadRead.Gone
            }

            else -> {
                val got = connection.read(buffer, end, buffer.size - end, left)
                end += maxOf(got, 0)
                if (got < 0) HeadRead.Gone else null
            }
        }
    }
}

/**
 * The answer to a request with [status]: [page] for 200, a fixed reason for anything else. Each
 * answer is fixed: nothing of the request is echoed. Headers keep the page out of caches, other
 * pages' frames and referrers, and close the connection.
 */
internal fun response(
    status: Int,
    page: CallbackPage,
): ByteArray {
    val (type, body) =
        when (status) {
            OK -> "text/html; charset=utf-8" to html(page)
            NOT_FOUND_STATUS -> "text/plain; charset=utf-8" to "Not Found"
            else -> "text/plain; charset=utf-8" to "Bad Request"
        }
    val bytes = body.toByteArray(Charsets.UTF_8)
    val reason =
        when (status) {
            OK -> "OK"
            NOT_FOUND_STATUS -> "Not Found"
            else -> "Bad Request"
        }
    val head =
        "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
            "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'\r\n" +
            "X-Frame-Options: DENY\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
    return head.toByteArray(Charsets.US_ASCII) + bytes
}

private fun html(page: CallbackPage): String =
    "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
        "<title>${escaped(page.title)}</title></head><body><p>${escaped(page.message)}</p></body></html>"

/** [text] with the characters HTML gives meaning to written as references. */
private fun escaped(text: String): String =
    buildString {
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

internal const val OK = 200

/** The most connections [LoopbackServer] may serve at a time. */
internal const val MAX_LOOPBACK_CONNECTIONS = 16

/** The most bytes a request head may take, its final empty line included. */
internal const val MAX_HEAD_BYTES = 8 * 1024

private const val CR = '\r'.code.toByte()
private const val LF = '\n'.code.toByte()

/** CR LF CR LF. */
private const val HEAD_END = 4
