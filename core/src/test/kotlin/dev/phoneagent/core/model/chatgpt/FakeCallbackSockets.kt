package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.time.Duration

/**
 * A [CallbackConnection] the test drives: what the client sends ([send], [end]) arrives in chunks
 * as the test sends them, so time between them is the test's; what the server writes is in
 * [written]. Reads wait in coroutine time.
 */
internal class FakeCallbackConnection : CallbackConnection {
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private var chunk: ByteArray? = null
    private var position = 0
    private var ended = false
    private val out = ByteArrayOutputStream()

    var closed = false
        private set

    /** Whether writes fail, as to a client that is gone. */
    var failWrites = false

    /** The timeouts the server read with, in order. */
    val timeouts = mutableListOf<Duration>()

    /** What the server wrote, as text. */
    val written: String get() = out.toString(Charsets.UTF_8)

    fun send(text: String) {
        incoming.trySend(text.toByteArray(Charsets.ISO_8859_1))
    }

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
        val current = chunk ?: withTimeoutOrNull(timeout) { incoming.receive() } ?: return 0
        if (current.isEmpty()) {
            ended = true
            return -1
        }
        val n = minOf(length, current.size - position)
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
        if (closed || failWrites) return false
        out.write(bytes)
        return true
    }

    override fun close() {
        closed = true
    }
}

/** A [CallbackListener] that hands out the connections the test [connect]s, in order. */
internal class FakeCallbackListener(
    override val port: Int = 47011,
) : CallbackListener {
    private val pending = Channel<FakeCallbackConnection>(Channel.UNLIMITED)

    var closed = false
        private set

    /** The timeouts the server accepted with, in order. */
    val timeouts = mutableListOf<Duration>()

    /** A new connection, accepted by the next [accept]. */
    fun connect(): FakeCallbackConnection = FakeCallbackConnection().also { pending.trySend(it) }

    override suspend fun accept(timeout: Duration): CallbackConnection? {
        timeouts += timeout
        check(!closed) { "accept after close" }
        return withTimeoutOrNull(timeout) { pending.receive() }
    }

    override fun close() {
        closed = true
    }
}
