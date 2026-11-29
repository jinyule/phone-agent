package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.CallerGone
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.WatchedBodies
import dev.phoneagent.core.model.anthropic.Kit.base
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import dev.phoneagent.core.model.cutReplyEnd
import dev.phoneagent.core.model.received
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import kotlin.coroutines.cancellation.CancellationException

/**
 * A reply that ends before message_stop, with and without the caller cancelled as it is read: cut
 * after a text event, ending in a malformed event, or a malformed whole JSON reply, each cancelled as
 * the read that found the end of the body returns; holding a whole malformed event, cancelled as the
 * read that brought it returns.
 */
class MessagesCutReplyEndTest {
    private val server = Kit.loopbackServer()

    @AfterEach
    fun closeServer() = server.close()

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
            assertEquals("network: stream ended before message_stop", ended.message)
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
            assertEquals(
                "bad response: event is not JSON: Unexpected JSON token at offset 1: " +
                    "Expected quotation mark '\"', but had 'b' instead at path: \$",
                ended.message,
            )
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
            assertEquals(
                "bad response: reply is not JSON: Unexpected JSON token at offset 1: " +
                    "Expected quotation mark '\"', but had 'b' instead at path: \$",
                ended.message,
            )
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
            assertEquals(
                "bad response: event is not JSON: Unexpected JSON token at offset 1: " +
                    "Expected quotation mark '\"', but had 'b' instead at path: \$",
                ended.message,
            )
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

private val CUT = Kit.TEXT_REPLY.substringBefore("event: content_block_stop")

/** A data line no blank line ends: the body's end dispatches it. */
private val MALFORMED_LAST = CUT + "data: {broken\n"

/** A malformed event its blank line ends, so it is parsed with the read that brought it. */
private val MALFORMED_EVENT = CUT + "data: {broken\n\n"

private const val MALFORMED_JSON = "{broken\n"
