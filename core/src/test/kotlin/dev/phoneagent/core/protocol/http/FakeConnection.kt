package dev.phoneagent.core.protocol.http

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.time.Duration

/**
 * A [Connection] the test drives: what the client sends ([send], [end]) arrives in chunks as the
 * test sends them (so time between them is the test's), what the server writes is in [written].
 * From write number [stuckFrom] (from 0) on, writes never complete; cancelled, they close the
 * connection as a socket's would.
 */
internal class FakeConnection(
    var stuckFrom: Int = Int.MAX_VALUE,
) : Connection {
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private var chunk: ByteArray? = null
    private var position = 0
    private var ended = false
    private val out = ByteArrayOutputStream()

    /** How many writes completed. */
    var writes = 0
        private set

    var closed = false
        private set

    var outputEnded = false
        private set

    /** The timeouts the server read with, in order. */
    val timeouts = mutableListOf<Duration>()

    /** How long a read takes, however much is there: one past its timeout gets nothing. */
    var readTime: Duration = Duration.ZERO

    /** The most bytes one read gets. */
    var readMax: Int = Int.MAX_VALUE

    /** What the server wrote, as text. */
    val written: String get() = synchronized(out) { out.toString(Charsets.UTF_8) }

    /** The client sends [bytes]. */
    fun send(bytes: ByteArray) {
        incoming.trySend(bytes)
    }

    fun send(text: String) = send(text.toByteArray(Charsets.UTF_8))

    /** The client closes its side. */
    fun end() {
        incoming.trySend(ByteArray(0))
    }

    @Suppress("ReturnCount") // One return per way a read ends, as a socket's.
    override suspend fun read(
        into: ByteArray,
        offset: Int,
        length: Int,
        timeout: Duration,
    ): Int {
        timeouts += timeout
        if (ended || closed) return -1
        delay(minOf(readTime, timeout))
        val current =
            (if (readTime > timeout) null else chunk ?: withTimeoutOrNull(timeout) { incoming.receive() }) ?: return 0
        if (current.isEmpty()) {
            ended = true
            return -1
        }
        val n = minOf(length, readMax, current.size - position)
        current.copyInto(into, offset, position, position + n)
        position += n
        if (position == current.size) {
            chunk = null
            position = 0
        } else {
            chunk = current
        }
        return n
    }

    override suspend fun write(bytes: ByteArray): Boolean {
        if (closed) return false
        if (writes >= stuckFrom) {
            try {
                awaitCancellation()
            } finally {
                closed = true
            }
        }
        synchronized(out) { out.write(bytes) }
        writes += 1
        return true
    }

    override fun endOutput() {
        outputEnded = true
    }

    override fun close() {
        closed = true
    }
}
