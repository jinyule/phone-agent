package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.anthropic.Kit.base
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import dev.phoneagent.core.model.cutReplyEnd
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/** A reply that ends before message_stop, read to its end, with and without the caller cancelled there. */
class MessagesCutReplyEndTest {
    private val server = Kit.loopbackServer()

    @AfterEach
    fun closeServer() = server.close()

    @Test
    fun `a caller cancelled as the read of a cut reply ends is cancelled, not failed`() =
        runTest {
            assertInstanceOf(CancellationException::class.java, end(cancel = true))
        }

    @Test
    fun `a cut reply nobody cancelled still fails as a network error`() =
        runTest {
            val ended = end(cancel = false)
            assertInstanceOf(ModelError.Network::class.java, ended)
            assertEquals("network: stream ended before message_stop", ended.message)
        }

    private suspend fun end(cancel: Boolean): Throwable {
        server.enqueueSse(Kit.TEXT_REPLY.substringBefore("event: content_block_stop"))
        return cutReplyEnd(
            cancel,
            make = { io, watch ->
                val client =
                    AnthropicTimeouts()
                        .client()
                        .newBuilder()
                        .addInterceptor(watch)
                        .build()
                AnthropicAdapters(client, Keys(), { Kit.NOW_MS }, io)
                    .model(Kit.profile(server.base(), Kit.KEY), Kit.MODEL, Kit.CAPABILITIES, Kit.blobs())
            },
            call = { it.complete(Kit.request()) {} },
        )
    }
}
