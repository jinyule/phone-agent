package dev.phoneagent.core.protocol.http

import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/** One client connection, as the server sees it: a byte stream each way. */
internal interface Connection {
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

    /** Writes [bytes] out; `false` when the connection failed. A cancelled write closes the connection. */
    suspend fun write(bytes: ByteArray): Boolean

    /** Ends the output after what was written (the client reads to its end); reading goes on. */
    fun endOutput()

    /** Closes the connection; a blocked read or write ends. */
    fun close()
}

/**
 * The reading side of a [Connection], request by request: a head within one deadline, then its
 * body within another. Bytes read past a head stay buffered for what follows.
 */
internal class Inbound(
    private val connection: Connection,
    private val time: TimeSource.WithComparableMarks,
) {
    private val buffer = ByteArray(ToolServerConfig.MAX_HEAD_BYTES)
    private var start = 0
    private var end = 0

    /** Whether bytes past the last request read are buffered: the next request came already. */
    fun buffered(): Boolean = start < end

    /**
     * The next request's head. Waits [idle] for its first byte ([Gone] when none comes, or the
     * stream ends), then gives the whole head [deadline] from that byte: one deadline, however
     * the bytes trickle in. Refused: 408 past the deadline, 431 when it does not fit in
     * [ToolServerConfig.MAX_HEAD_BYTES], 400 at a CR not followed by LF or an LF not after CR.
     * A stream that ends inside a head is [Gone].
     */
    suspend fun head(
        idle: Duration,
        deadline: Duration,
    ): HeadRead {
        buffer.copyInto(buffer, 0, start, end)
        end -= start
        start = 0
        if (end == 0 && fill(time.markNow() + idle) <= 0) return Gone
        val until = time.markNow() + deadline
        var scanned = 0
        var found: HeadRead? = null
        while (found == null) {
            val from = scanned
            scanned = end
            found = scan(from) ?: more(until)
        }
        return found
    }

    /** Scans the bytes from [from]: the head when it is complete, a refusal, else `null`. */
    private fun scan(from: Int): HeadRead? {
        var found: HeadRead? = null
        var i = from
        while (found == null && i < end) {
            val lf = buffer[i] == LF
            found =
                when {
                    // An LF not after CR, or anything but LF after CR.
                    lf != (i > 0 && buffer[i - 1] == CR) -> {
                        Refusal(BAD_REQUEST)
                    }

                    lf && i >= HEAD_END - 1 && buffer[i - 2] == LF -> {
                        start = i + 1
                        HeadRead.Bytes(buffer.copyOfRange(0, i + 1 - HEAD_END))
                    }

                    else -> {
                        null
                    }
                }
            i += 1
        }
        return found
    }

    /** Reads more of a head before [until]: `null` when some came, else why the head ends here. */
    private suspend fun more(until: ComparableTimeMark): HeadRead? {
        if (end == buffer.size) return Refusal(HEADERS_TOO_LARGE)
        val got = fill(until)
        return if (got > 0) {
            null
        } else if (got == 0) {
            Refusal(REQUEST_TIMEOUT)
        } else {
            Gone
        }
    }

    /**
     * The body: [length] bytes, the buffered ones first, within [deadline]. Refused 408 past it;
     * [Gone] when the stream ends first.
     */
    suspend fun body(
        length: Int,
        deadline: Duration,
    ): BodyRead {
        val body = ByteArray(length)
        val buffered = minOf(end - start, length)
        buffer.copyInto(body, 0, start, start + buffered)
        start += buffered
        val until = time.markNow() + deadline
        var filled = buffered
        var outcome: BodyRead? = null
        while (outcome == null) {
            if (filled == length) {
                outcome = BodyRead.Bytes(body)
            } else {
                val got = read(body, filled, length - filled, until)
                filled += maxOf(got, 0)
                outcome =
                    if (got > 0) {
                        null
                    } else if (got == 0) {
                        Refusal(REQUEST_TIMEOUT)
                    } else {
                        Gone
                    }
            }
        }
        return outcome
    }

    /** Reads and drops what arrives [within] that long, or until the stream ends. */
    suspend fun drain(within: Duration) {
        val until = time.markNow() + within
        while (read(buffer, 0, buffer.size, until) > 0) {
            // Dropped: nothing after a refusal is read as a request.
        }
    }

    /** Suspends until anything arrives or the stream ends: the client sent more, or left. */
    suspend fun awaitAny() {
        connection.read(ByteArray(1), 0, 1, Duration.INFINITE)
    }

    /** Reads into the buffer's free end before [until]; what [Connection.read] returned. */
    private suspend fun fill(until: ComparableTimeMark): Int =
        read(buffer, end, buffer.size - end, until).also { if (it > 0) end += it }

    private suspend fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
        until: ComparableTimeMark,
    ): Int {
        val left = until - time.markNow()
        return if (left.isPositive()) connection.read(into, offset, length, left) else 0
    }
}

private const val CR = '\r'.code.toByte()
private const val LF = '\n'.code.toByte()

/** CR LF CR LF. */
private const val HEAD_END = 4
