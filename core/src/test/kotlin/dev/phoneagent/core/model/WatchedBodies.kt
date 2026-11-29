package dev.phoneagent.core.model

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer

/**
 * An application interceptor that watches each response body its client reads. [onRead] runs on
 * the reading thread as each read of a body starts, with the bytes that body gave so far; [given]
 * counts the bytes all its bodies gave; [ended] turns true once a read found the end of a body.
 */
internal class WatchedBodies(
    private val onRead: (consumed: Long) -> Unit = {},
) : Interceptor {
    @Volatile
    var given: Long = 0
        private set

    @Volatile
    var ended: Boolean = false
        private set

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body
        val watched =
            object : ForwardingSource(body.source()) {
                private var consumed = 0L

                override fun read(
                    sink: Buffer,
                    byteCount: Long,
                ): Long {
                    onRead(consumed)
                    val read = super.read(sink, byteCount)
                    if (read == -1L) {
                        ended = true
                    } else {
                        consumed += read
                        given += read
                    }
                    return read
                }
            }
        return response
            .newBuilder()
            .body(watched.buffer().asResponseBody(body.contentType(), body.contentLength()))
            .build()
    }
}
