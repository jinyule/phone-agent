package dev.phoneagent.app.model.setup

import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Streamed replies whose end is held back, as from a server that sends the end of a reply apart
 * from the rest: the body goes out at once as one chunk, the chunk that ends the reply only once
 * this is closed (or [HELD_END_SECONDS] later). A client that closes such a reply before then has
 * to read the socket for its end while closing, however its threads are scheduled.
 */
internal class HeldEnds : AutoCloseable {
    private val released = CountDownLatch(1)

    /** A `200` reply of [contentType] carrying [body], with its end held back. */
    fun reply(
        contentType: String,
        body: String,
    ): MockResponse =
        MockResponse
            .Builder()
            .setHeader("Content-Type", contentType)
            .body(Body(body.encodeUtf8(), released))
            .removeHeader("Content-Length")
            .setHeader("Transfer-Encoding", "chunked")
            .build()

    /** Lets every held end go out. */
    override fun close() {
        released.countDown()
    }

    private class Body(
        private val bytes: ByteString,
        private val released: CountDownLatch,
    ) : MockResponseBody {
        override val contentLength: Long get() = -1

        override fun writeTo(sink: BufferedSink) {
            sink
                .writeHexadecimalUnsignedLong(bytes.size.toLong())
                .writeUtf8("\r\n")
                .write(bytes)
                .writeUtf8("\r\n")
            sink.flush()
            released.await(HELD_END_SECONDS, TimeUnit.SECONDS)
            // The server ends a chunked reply with its trailers after this last chunk.
            sink.writeUtf8("0\r\n")
        }
    }

    private companion object {
        const val HELD_END_SECONDS = 30L
    }
}
