package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.cutReplyEnd
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.send
import kotlinx.coroutines.test.runTest
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/** A reply that ends before response.completed, read to its end, with and without the caller cancelled there. */
class ResponsesCutReplyEndTest {
    @StartStop
    private val server = Kit.server()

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
            assertEquals("network: stream ended before response.completed", ended.message)
        }

    private suspend fun end(cancel: Boolean): Throwable {
        server.enqueueSse(Kit.sse("""{"type":"response.output_text.delta","delta":"Hi"}""", done = false))
        return cutReplyEnd(
            cancel,
            make = { io, watch ->
                val client =
                    HttpTimeouts()
                        .client()
                        .newBuilder()
                        .addInterceptor(watch)
                        .build()
                OpenAiAdapters(client, Keys(), { Kit.NOW_MS }, io, Kit.ids())
                    .unprobed(
                        Kit.profile(server.base(), ModelProtocol.OPENAI_RESPONSES),
                        Kit.MODEL,
                        Kit.capabilities(),
                        Kit.blobs(),
                    )
            },
            call = { it.send(Kit.request()) },
        )
    }
}
