package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.ModelError
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Blocking OkHttp calls behind a suspend API. Blocking reads run on [io]; results come back to the
 * calling coroutine, so stream handlers (and `onDelta`) run there. Cancelling the caller cancels
 * the HTTP call, which aborts a read in progress. Transport failures become [ModelError.Network],
 * described by type and step, never by their text ([Unquoted.io]); `CancellationException` always
 * wins over the `IOException` a cancelled call produces.
 *
 * A copy of the OpenAI adapters' transport (capabilities may not share code); keep them in step.
 */
internal class HttpTransport(
    private val client: OkHttpClient,
    private val io: CoroutineDispatcher,
    private val limits: AnthropicReplyLimits,
) {
    /**
     * Sends [request] and passes the open response to [read]; the response is closed afterwards.
     * Ownership of the response cannot get lost: the I/O block stores it before returning, and
     * unless [read] finishes normally (cancellation, including one that lands after `execute()`
     * returned but before the caller resumed, or any failure, a reply past its limits too) the
     * call is cancelled first and the stored response closed after: closing the response of a call
     * still going would read the rest of its body, for a while, to keep the connection for reuse.
     * An HTTP/1.1 response still being read when [read] fails so leaves the pool with its
     * connection. One whose body was read to its end, a fixed-length body that the read past a
     * limit finished included, may have handed its connection back to the pool already. A [read]
     * that finishes closes the response as it is, and its connection can be reused.
     */
    suspend fun <T> send(
        request: Request,
        redactor: Redactor,
        read: suspend (HttpReply) -> T,
    ): T {
        val call = client.newCall(request)
        val executed = AtomicReference<Response?>()
        val finished = AtomicBoolean(false)
        return coroutineScope {
            // Interrupts a blocking execute() or read when the caller is cancelled meanwhile.
            val canceller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finished.get()) call.cancel()
                    }
                }
            try {
                val response = blocking(io, SENDING) { call.execute().also(executed::set) }
                read(HttpReply(response, io, redactor, limits)).also {
                    finished.set(true)
                    response.close()
                }
            } finally {
                if (!finished.get()) {
                    call.cancel()
                    executed.get()?.close()
                }
                canceller.cancel()
            }
        }
    }
}

/**
 * An open HTTP response. Reads suspend the caller and block a thread of the I/O dispatcher.
 * [lineEnds] finds the first line end in a buffer at or after an offset, or -1: production code
 * always passes [firstLineEnd]; only tests pass another, to count the bytes it looks at.
 */
internal class HttpReply(
    private val response: Response,
    private val io: CoroutineDispatcher,
    private val redactor: Redactor,
    private val limits: AnthropicReplyLimits,
    private val lineEnds: (Buffer, Long) -> Long = ::firstLineEnd,
) {
    val status: Int get() = response.code
    val headers: Headers get() = RetryAfterStash.restore(response.headers)
    val successful: Boolean get() = response.isSuccessful

    /**
     * Up to [limit] characters of an error body (HTML pages can be large) as UTF-8 text with the
     * request's secrets masked ([Redactor.exact]; credential shapes are masked once the body is
     * decoded, [AnthropicError.parse]). It masks before it cuts: [Redactor.reach] bytes past [limit]
     * are read as well, so a secret that straddles the limit is masked whole. When the body goes on
     * past what was read, the code point the read split and the [Redactor.openEnd] are dropped
     * before the cut; after a cut its [Redactor.openEnd] is dropped too, so no start of a plainly
     * written shape the cut split is left. A secret written with other escapes and cut inside is
     * not recognized (model-layer §2, known gaps). The cut never splits a surrogate pair.
     */
    suspend fun maskedText(limit: Int = ERROR_BODY_LIMIT): String =
        blocking(io, READING_ERROR) {
            val source = response.body.source()
            val wanted = limit.toLong() + redactor.reach
            val more = source.request(wanted + 1)
            val end = if (more) codePointStart(source.buffer, wanted) else source.buffer.size
            val masked = redactor.exact(source.buffer.readUtf8(end))
            val read = if (more) masked.dropLast(redactor.openEnd(masked)) else masked
            val kept = cut(read, limit)
            if (kept.length < read.length) kept.dropLast(redactor.openEnd(kept)) else kept
        }

    /** A line ended by CR whose LF (if any) has not been read yet. */
    private var lfPending = false

    /** Bytes at the start of the buffer already looked at for a line end; none of them is one. */
    private var scanned = 0L

    /**
     * Body bytes received so far: what the buffer already held when lines were first read (read
     * ahead by whoever read the body before), then what each read for lines added to it.
     */
    private var received = 0L

    /** Whether lines were read before, so the bytes buffered then are in [received]. */
    private var counting = false

    /**
     * The next lines of the body without terminators: blocks for one, then takes every complete
     * line already buffered. LF, CRLF and a lone CR each end a line (WHATWG SSE), also when a
     * CRLF is split between two reads. A last line without terminator still counts. `null` at the
     * end of the body. As reads go on, each byte is looked at once for a line end however the body
     * is cut into reads, an LF right after a CR not at all; a line past a limit is looked at once
     * more, by the call that fails on it, so the time stays linear.
     *
     * Fails with [ModelError.BadResponse] (fixed text, [ModelError.discardsStreamed]) once a line
     * is longer than [AnthropicReplyLimits.maxLineBytes], its terminator not counted, or the body bytes
     * received pass [AnthropicReplyLimits.maxReplyBytes]: a line that never ends fails within a read past
     * the line limit, a body that never ends within a read past the reply limit. The lines before
     * the one that passes a limit are handed out first (a line is within the reply limit when its
     * terminator is) and the failure comes at the next call; no byte past the reply limit is handed
     * out. So what is handed out, and how the reply fails, do not depend on how the body is cut into
     * reads. A line that passes the line limit at a byte within the reply limit fails as too long a
     * line, any other as too long a reply. A caller cancelled by the time the read that fails returns
     * ends with its cancellation instead: the reply is not judged for a caller that is gone.
     */
    suspend fun lines(): List<String>? =
        try {
            blocking(io, READING) { readLines(response.body.source()) }
        } catch (failed: ModelError.BadResponse) {
            // A failure reaches a caller cancelled meanwhile too: withContext does not check for it.
            currentCoroutineContext().ensureActive()
            throw failed
        }

    private fun readLines(source: BufferedSource): List<String>? {
        val lines = mutableListOf<String>()
        val buffer = source.buffer
        if (!counting) {
            counting = true
            received = buffer.size
        }
        while (true) {
            takeBuffered(buffer, lines)
            if (lines.isNotEmpty()) return lines
            // What is buffered now starts with a line whose end has not arrived, or is not within both limits.
            if (received > limits.maxReplyBytes) {
                requireLine(withinReply(buffer))
                throw limits.replyTooLong()
            }
            requireLine(buffer.size)
            val before = buffer.size
            // Blocks for at least one more byte; false = the body ended, and what is left is its last line.
            if (!source.request(before + 1)) {
                scanned = 0
                return if (buffer.size > 0) listOf(buffer.readUtf8()) else null
            }
            received += buffer.size - before
        }
    }

    /** How many bytes at the start of [buffer] are within the reply limit; negative when none is. */
    private fun withinReply(buffer: Buffer): Long = limits.maxReplyBytes - (received - buffer.size)

    /** Fails the reply when a line of [length] bytes is longer than [AnthropicReplyLimits.maxLineBytes]. */
    private fun requireLine(length: Long) {
        if (length > limits.maxLineBytes) throw limits.lineTooLong()
    }

    /**
     * Moves the complete lines at the start of [buffer] to [lines], up to the first that does not
     * end within the reply limit or is longer than the line limit: [readLines] fails on that one at
     * its next call, once the lines before it are handed out, looking for its end once more.
     */
    private fun takeBuffered(
        buffer: Buffer,
        lines: MutableList<String>,
    ) {
        while (true) {
            if (lfPending && buffer.size > 0) {
                if (buffer[0] == LF) buffer.skip(1)
                lfPending = false
            }
            val end = lineEnd(buffer)
            if (end < 0 || end >= withinReply(buffer) || end > limits.maxLineBytes) return
            lines += buffer.readUtf8(end)
            lfPending = buffer.readByte() == CR
        }
    }

    /**
     * Where the first line end in [buffer] is, or -1. After a look that found none, looks only at
     * the bytes added since; after one that found a line end, looks from the start of [buffer],
     * which the caller has taken that line out of unless the line is past a limit.
     */
    private fun lineEnd(buffer: Buffer): Long {
        val end = lineEnds(buffer, scanned)
        scanned = if (end < 0) buffer.size else 0
        return end
    }

    /**
     * Reads a successful body to the end, or until [onEvent] returns `true` (the protocol's
     * terminal event). A body whose first non-blank line starts with `{` is a whole JSON reply
     * (servers that ignore `stream:true`) and goes to [onJson] instead, whatever the content type.
     * A caller cancelled by the time a read returns ends with its cancellation before anything is
     * parsed from that read, the last event or whole JSON reply the end of the body completes
     * included, also when the read returned without suspending.
     * Past a limit ([lines]) the events that ended within it are dispatched before the failure: a
     * terminal one among them ends the reply, as the bytes after it are never parsed.
     */
    suspend fun readEvents(
        onEvent: (SseEvent) -> Boolean,
        onJson: (String) -> Unit,
    ) {
        val parser = SseParser()
        var json: StringBuilder? = null
        var started = false
        while (true) {
            val lines = lines()
            currentCoroutineContext().ensureActive()
            if (lines == null) break
            for (line in lines) {
                if (!started && line.isBlank()) continue
                if (!started && line.trimStart().startsWith("{")) json = StringBuilder()
                started = true
                if (json != null) {
                    json.append(line).append('\n')
                } else {
                    val event = parser.line(line)
                    if (event != null && onEvent(event)) return
                }
            }
        }
        if (json != null) onJson(json.toString()) else parser.finish()?.let(onEvent)
    }

    private companion object {
        const val ERROR_BODY_LIMIT = 64 * 1024
        const val LF = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
    }
}

/** Bytes that end a line. */
private val TERMINATORS = "\r\n".encodeUtf8()

/** Where the first line end in [buffer] at or after [from] is, or -1. */
internal fun firstLineEnd(
    buffer: Buffer,
    from: Long,
): Long = buffer.indexOfElement(TERMINATORS, from)

/**
 * Where a read of [buffer] that stops at byte [end] must stop so it splits no code point: [end],
 * or the start of the code point that byte [end] continues.
 */
private fun codePointStart(
    buffer: Buffer,
    end: Long,
): Long {
    var start = end
    while (start > 0 && end - start < MAX_CONTINUATIONS && continues(buffer[start])) start--
    return start
}

/** Whether [byte] continues a UTF-8 code point (`10xxxxxx`). */
private fun continues(byte: Byte): Boolean = (byte.toInt() and UTF8_TOP_BITS) == UTF8_CONTINUATION

/** A UTF-8 code point has at most three continuation bytes. */
private const val MAX_CONTINUATIONS = 3
private const val UTF8_TOP_BITS = 0xC0
private const val UTF8_CONTINUATION = 0x80

/** The first [limit] characters of [text], one fewer when the last of them would be half a surrogate pair. */
private fun cut(
    text: String,
    limit: Int,
): String =
    when {
        text.length <= limit -> text
        text[limit - 1].isHighSurrogate() -> text.take(limit - 1)
        else -> text.take(limit)
    }

/**
 * Keeps OkHttp from resending a 503 on its own: its follow-up logic retries a 503 whose
 * `Retry-After` is 0 whatever the client's retry settings say. As a network interceptor it moves
 * the header under [NAME] before that logic sees the response; [HttpReply.headers] moves it back,
 * so error mapping reads `Retry-After` as the server sent it. Values move unchecked: one HTTP does
 * not allow (non-ASCII) stays as it is, and error mapping finds no wait in it.
 */
internal object RetryAfterStash : Interceptor {
    const val NAME: String = "PhoneAgent-Retry-After"
    private const val RETRY_AFTER = "Retry-After"

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        return if (response.header(RETRY_AFTER) == null) {
            response
        } else {
            response.newBuilder().headers(moved(response.headers, RETRY_AFTER, NAME)).build()
        }
    }

    /** [headers] with the stashed value back under `Retry-After`. */
    fun restore(headers: Headers): Headers = if (headers[NAME] == null) headers else moved(headers, NAME, RETRY_AFTER)

    private fun moved(
        headers: Headers,
        from: String,
        to: String,
    ): Headers {
        val builder = headers.newBuilder().removeAll(from)
        // Not add(): its check of the value throws with the value quoted, and the value is the server's.
        headers.values(from).forEach { builder.addUnsafeNonAscii(to, it) }
        return builder.build()
    }
}

/**
 * Runs blocking I/O on [io], [step] naming it. An `IOException` becomes [ModelError.Network],
 * unless the caller was cancelled meanwhile (the cancelled call is what failed the read), in which
 * case cancellation propagates. Exception text can quote the server (status lines, chunk size
 * lines, cut lines in hex), so the error says what failed by its type and [step] ([Unquoted.io])
 * and its cause keeps class names and stack traces only ([Unquoted.bare]). An
 * `IllegalArgumentException` (OkHttp rejecting a value the server sent) becomes
 * [ModelError.BadResponse] with fixed text and no cause; [HttpTransport.send] then cancels the call
 * and closes the response it holds.
 */
private suspend fun <T> blocking(
    io: CoroutineDispatcher,
    step: String,
    block: () -> T,
): T =
    try {
        withContext(io) { block() }
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw ModelError.Network(Unquoted.io(e, step), Unquoted.bare(e))
    } catch (ignoredQuotingValidation: IllegalArgumentException) {
        // OkHttp's validation errors quote the rejected value whole, and the value is the server's.
        throw ModelError.BadResponse(INVALID_HTTP)
    }

/** What a response OkHttp rejected fails with. */
private const val INVALID_HTTP = "the server sent a response HTTP does not allow"

/** The steps [blocking] names: the exchange up to the response headers, the reply, an error body. */
private const val SENDING = "sending the request"
private const val READING = "reading the reply"
private const val READING_ERROR = "reading the error body"
