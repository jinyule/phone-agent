package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.CallerGone
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.WatchedBodies
import dev.phoneagent.core.model.cutReplyEnd
import dev.phoneagent.core.model.openai.Kit.base
import dev.phoneagent.core.model.openai.Kit.enqueueSse
import dev.phoneagent.core.model.openai.Kit.send
import dev.phoneagent.core.model.received
import kotlinx.coroutines.test.runTest
import mockwebserver3.junit5.StartStop
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * A reply that ends before `[DONE]` and a finish_reason, with and without the caller cancelled as it
 * is read: cut after a content chunk, ending in a malformed event, or a malformed whole JSON reply,
 * each cancelled as the read that found the end of the body returns; holding a whole malformed event,
 * cancelled as the read that brought it returns.
 */
class ChatCompletionsCutReplyEndTest {
    @StartStop
    private val server = Kit.server()

    @Test
    fun `a caller cancelled as the read of a cut reply ends is cancelled, not failed`() =
        runTest {
            val gone = CallerGone()
            assertSame(gone, end(CUT, gone))
        }

    @Test
    fun `a cut reply nobody cancelled still fails as a network error`() =
        runTest {
            val ended = end(CUT, cancelWith = null)
            assertInstanceOf(ModelError.Network::class.java, ended)
            assertEquals("network: stream ended before [DONE] or a finish_reason", ended.message)
        }

    @Test
    fun `a caller cancelled as the read of a reply ending in a malformed event ends is cancelled, not failed`() =
        runTest {
            val gone = CallerGone()
            assertSame(gone, end(MALFORMED_LAST, gone))
        }

    @Test
    fun `a reply ending in a malformed event nobody cancelled still fails as a bad response`() =
        runTest {
            val ended = end(MALFORMED_LAST, cancelWith = null)
            assertInstanceOf(ModelError.BadResponse::class.java, ended)
            assertEquals("bad response: chunk is not JSON (7 characters)", ended.message)
        }

    @Test
    fun `a caller cancelled as the read of a malformed whole JSON reply ends is cancelled, not failed`() =
        runTest {
            val gone = CallerGone()
            assertSame(gone, end(MALFORMED_JSON, gone))
        }

    @Test
    fun `a malformed whole JSON reply nobody cancelled still fails as a bad response`() =
        runTest {
            val ended = end(MALFORMED_JSON, cancelWith = null)
            assertInstanceOf(ModelError.BadResponse::class.java, ended)
            assertEquals("bad response: chunk is not JSON (8 characters)", ended.message)
        }

    @Test
    fun `a caller cancelled as a read returns a whole malformed event is cancelled, not failed`() =
        runTest {
            val gone = CallerGone()
            assertSame(gone, end(MALFORMED_EVENT, gone, at = received(MALFORMED_EVENT)))
        }

    @Test
    fun `a whole malformed event nobody cancelled still fails as a bad response`() =
        runTest {
            val ended = end(MALFORMED_EVENT, cancelWith = null, at = received(MALFORMED_EVENT))
            assertInstanceOf(ModelError.BadResponse::class.java, ended)
            assertEquals("bad response: chunk is not JSON (7 characters)", ended.message)
        }

    private suspend fun end(
        body: String,
        cancelWith: CancellationException?,
        at: (WatchedBodies) -> Boolean = { it.ended },
    ): Throwable {
        server.enqueueSse(body)
        return cutReplyEnd(
            cancelWith,
            at,
            make = { io, watch ->
                val client =
                    HttpTimeouts()
                        .client()
                        .newBuilder()
                        .addInterceptor(watch)
                        .build()
                OpenAiAdapters(client, Keys(), { Kit.NOW_MS }, io, Kit.ids())
                    .unprobed(
                        Kit.profile(server.base(), ModelProtocol.OPENAI_CHAT_COMPLETIONS),
                        Kit.MODEL,
                        Kit.capabilities(),
                        Kit.blobs(),
                    )
            },
            call = { it.send(Kit.request()) },
        )
    }
}

private val CUT =
    Kit.sse(
        """{"id":"c","choices":[{"index":0,"delta":{"content":"Hi"},"finish_reason":null}]}""",
        done = false,
    )

/** A data line no blank line ends: the body's end dispatches it. */
private val MALFORMED_LAST = CUT + "data: {broken\n"

/** A malformed event its blank line ends, so it is parsed with the read that brought it. */
private val MALFORMED_EVENT = CUT + "data: {broken\n\n"

private const val MALFORMED_JSON = "{broken\n"
