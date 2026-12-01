package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.CallerGone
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
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.coroutines.cancellation.CancellationException

/**
 * A reply past its limits ([ReplyLimits]) whose caller is cancelled as the read that takes it past a
 * limit returns ends with the caller's cancellation, as any read that returns to a cancelled caller
 * does: whether that read fails at once or first hands out the lines that end within the limit,
 * nothing it read is parsed and the reply is not judged too long. Nobody cancelled, it fails as too
 * long. Both protocols read through the same reply.
 */
class CancelledPastLimitTest {
    @StartStop
    private val server = Kit.server()

    @ParameterizedTest
    @EnumSource(Past::class)
    fun `a caller cancelled as the read that takes a reply past a limit returns is cancelled, not failed`(past: Past) =
        runTest {
            val gone = CallerGone()
            // Both protocols are read before either is checked, so a failure reports both.
            val ends = PROTOCOLS.associateWith { end(past, it, gone) }
            assertAll(ends.map { (protocol, ended) -> { assertSame(gone, ended, "$protocol") } })
        }

    @ParameterizedTest
    @EnumSource(Past::class)
    fun `a reply past a limit nobody cancelled still fails as too long`(past: Past) =
        runTest {
            val ends = PROTOCOLS.associateWith { end(past, it, cancelWith = null) }
            assertAll(
                ends.flatMap { (protocol, ended) ->
                    listOf(
                        { assertInstanceOf(ModelError.BadResponse::class.java, ended, "$protocol") },
                        { assertEquals(past.failure, ended.message, "$protocol") },
                    )
                },
            )
        }

    private suspend fun end(
        past: Past,
        protocol: ModelProtocol,
        cancelWith: CancellationException?,
    ): Throwable {
        server.enqueueSse(past.body)
        return cutReplyEnd(
            cancelWith,
            at = { it.given > past.limit },
            make = { io, watch ->
                val client =
                    HttpTimeouts()
                        .client()
                        .newBuilder()
                        .addInterceptor(watch)
                        .build()
                OpenAiAdapters(client, Keys(), { Kit.NOW_MS }, io, Kit.ids(), LIMITS)
                    .unprobed(Kit.profile(server.base(), protocol), Kit.MODEL, Kit.capabilities(), Kit.blobs())
            },
            call = { it.send(Kit.request()) },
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
private val LIMITS = ReplyLimits(LINE.toLong(), REPLY.toLong())
private const val LINE_TOO_LONG = "a line of the reply is longer than $LINE bytes"
private const val REPLY_TOO_LONG = "the reply is longer than $REPLY bytes"
private val PROTOCOLS = listOf(ModelProtocol.OPENAI_CHAT_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES)

/** An event a little shorter than the line limit. */
private val LONG_EVENT = "data: " + "x".repeat(LINE - 100) + "\n\n"

/** Comment lines of about [bytes] bytes. */
private fun comments(bytes: Int): String = ": ping\n".repeat(bytes / PING)

/** The bytes of `: ping` and its line end. */
private const val PING = 7
