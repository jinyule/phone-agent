package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.model.CallerGone
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.anthropic.Kit.base
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import dev.phoneagent.core.model.cutReplyEnd
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.coroutines.cancellation.CancellationException

/**
 * A reply past its limits ([AnthropicReplyLimits]) whose caller is cancelled as the read that takes it past a
 * limit returns ends with the caller's cancellation, as any read that returns to a cancelled caller
 * does: whether that read fails at once or first hands out the lines that end within the limit,
 * nothing it read is parsed and the reply is not judged too long. Nobody cancelled, it fails as too
 * long.
 */
class CancelledPastLimitTest {
    private val server = Kit.loopbackServer()

    @AfterEach
    fun closeServer() = server.close()

    @ParameterizedTest
    @EnumSource(Past::class)
    fun `a caller cancelled as the read that takes a reply past a limit returns is cancelled, not failed`(past: Past) =
        runTest {
            val gone = CallerGone()
            assertSame(gone, end(past, gone))
        }

    @ParameterizedTest
    @EnumSource(Past::class)
    fun `a reply past a limit nobody cancelled still fails as too long`(past: Past) =
        runTest {
            val ended = end(past, cancelWith = null)
            assertInstanceOf(ModelError.BadResponse::class.java, ended)
            assertEquals(past.failure, ended.message)
        }

    private suspend fun end(
        past: Past,
        cancelWith: CancellationException?,
    ): Throwable {
        server.enqueueSse(past.body)
        return cutReplyEnd(
            cancelWith,
            at = { it.given > past.limit },
            make = { io, watch ->
                val client =
                    AnthropicTimeouts()
                        .client()
                        .newBuilder()
                        .addInterceptor(watch)
                        .build()
                AnthropicAdapters(client, Keys(), { Kit.NOW_MS }, io, LIMITS)
                    .model(Kit.profile(server.base(), Kit.KEY), Kit.MODEL, Kit.CAPABILITIES, Kit.blobs())
            },
            call = { it.complete(Kit.request()) {} },
        )
    }

    /** How a reply goes past [LIMITS], the limit it passes ([limit]), and its failure when nobody cancels. */
    enum class Past(
        val body: String,
        val limit: Int,
        val failure: String,
    ) {
        /** One line past the line limit: the read that passes it fails at once. */
        LINE_AT_ONCE("data: " + "x".repeat(LINE) + "\n\n", LINE, "bad response: $LINE_TOO_LONG"),

        /** A line within the line limit that starts within the reply limit and ends past it. */
        REPLY_AT_ONCE(comments(REPLY - LINE / 2) + LONG_EVENT, REPLY, "bad response: $REPLY_TOO_LONG"),

        /** Short lines across the reply limit: the read that passes it first hands out those within it. */
        REPLY_AFTER_LINES(comments(REPLY + LINE / 2), REPLY, "bad response: $REPLY_TOO_LONG"),
    }
}

/** The shortest line limit, and twice that for the reply. */
private const val LINE = 64 * 1024
private const val REPLY = 2 * LINE
private val LIMITS = AnthropicReplyLimits(LINE.toLong(), REPLY.toLong())
private const val LINE_TOO_LONG = "a line of the reply is longer than $LINE bytes"
private const val REPLY_TOO_LONG = "the reply is longer than $REPLY bytes"

/** An event a little shorter than the line limit. */
private val LONG_EVENT = "data: " + "x".repeat(LINE - 100) + "\n\n"

/** Comment lines of about [bytes] bytes. */
private fun comments(bytes: Int): String = ": ping\n".repeat(bytes / PING)

/** The bytes of `: ping` and its line end. */
private const val PING = 7
