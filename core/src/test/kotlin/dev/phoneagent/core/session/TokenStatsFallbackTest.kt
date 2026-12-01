package dev.phoneagent.core.session

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * [tokenStats] of a reply a server-side fallback served: which key each declined round counts
 * under. Shapes as the refusals-and-fallback page lists them: every declined hop a `message` round
 * of its own model, the last a `fallback_message`, a `fallback` block at each handoff.
 */
class TokenStatsFallbackTest {
    private val anthropic = ProviderId("anthropic")
    private val opus = ModelId("claude-opus-5-5")
    private val opus5 = ModelId("claude-opus-5")
    private val opus48 = ModelId("claude-opus-4-8")

    /** The reply, 25 in and 10 out, and the `fallback_message` round of claude-opus-4-8 that produced it. */
    private val served = TokenTally(reported = 1, inputTokens = 25, outputTokens = 10)
    private val opus48Round = round("fallback_message", "claude-opus-4-8", 25, 10)

    private fun main(model: ModelId = opus) = TokenStatsKey(RequestKind.MAIN, anthropic, model)

    /** A `fallback` block: [from] declined, [to] continued. */
    private fun block(
        from: ModelId,
        to: ModelId,
    ) = """{"type":"fallback","from":{"model":"${from.value}"},"to":{"model":"${to.value}"}}"""

    /** A `usage_iterations` entry of [type] for [model]. */
    private fun round(
        type: String,
        model: String,
        input: Int,
        output: Int,
    ) = """{"type":"$type","model":"$model","input_tokens":$input,"output_tokens":$output}"""

    private fun declined(
        input: Long,
        output: Long,
    ) = TokenTally(declinedRounds = 1, declinedInputTokens = input, declinedOutputTokens = output)

    /** The tallies of one reply to a request for claude-opus-5-5, with [metadata]. */
    private fun stats(metadata: String): Map<TokenStatsKey, TokenTally> {
        val reply =
            AssistantMessage(
                1,
                anthropic,
                opus,
                listOf(Part.Text("好")),
                StopReason.END_TURN,
                Usage(25, 10),
                providerMetadata = Json.parseToJsonElement(metadata).jsonObject,
            )
        return tokenStats(listOf(SessionRecord(1, 0, reply)))
    }

    @Test
    fun `the declined round of the model asked for counts under the name the request used, not the dated one`() {
        val metadata =
            """{"served_model":"claude-opus-4-8","fallbacks":[${block(opus, opus48)}],"usage_iterations":[""" +
                """${round("message", "claude-opus-5-5-20261101", 11, 2)},$opus48Round]}"""
        assertEquals(mapOf(main(opus48) to served, main() to declined(11, 2)), stats(metadata))
    }

    @Test
    fun `each hop a fallback chain declined counts under its own model`() {
        val metadata =
            """{"served_model":"claude-opus-4-8","fallbacks":[${block(opus, opus5)},${block(opus5, opus48)}],""" +
                """"usage_iterations":[${round("message", "claude-opus-5-5-20261101", 11, 2)},""" +
                """${round("message", "claude-opus-5", 13, 3)},$opus48Round]}"""
        assertEquals(
            mapOf(main(opus48) to served, main() to declined(11, 2), main(opus5) to declined(13, 3)),
            stats(metadata),
        )
    }

    @Test
    fun `a model sticky routing went to counts its declined round, not the model asked for`() {
        // Sticky routing skipped the model asked for; the fallback block names the model that declined.
        val metadata =
            """{"served_model":"claude-opus-4-8","fallbacks":[${block(opus5, opus48)}],"usage_iterations":[""" +
                """${round("message", "claude-opus-5", 13, 3)},$opus48Round]}"""
        assertEquals(mapOf(main(opus48) to served, main(opus5) to declined(13, 3)), stats(metadata))
    }

    @Test
    fun `a declined fallback_message counts under its own model, first or not`() {
        // Not a documented shape: tolerated, and never taken for the round of the model asked for.
        val blocks = """"fallbacks":[${block(opus, opus5)},${block(opus5, opus48)}]"""
        val opus5Round = round("fallback_message", "claude-opus-5", 13, 3)
        val second =
            """{"served_model":"claude-opus-4-8",$blocks,"usage_iterations":[""" +
                """${round("message", "claude-opus-5-5-20261101", 11, 2)},$opus5Round,$opus48Round]}"""
        val first = """{"served_model":"claude-opus-4-8",$blocks,"usage_iterations":[$opus5Round,$opus48Round]}"""
        assertAll(
            {
                assertEquals(
                    mapOf(main(opus48) to served, main() to declined(11, 2), main(opus5) to declined(13, 3)),
                    stats(second),
                    "second",
                )
            },
            { assertEquals(mapOf(main(opus48) to served, main(opus5) to declined(13, 3)), stats(first), "first") },
        )
    }

    @Test
    fun `only a declined round counted under its own model needs a readable one`() {
        val noModel = """{"type":"message","input_tokens":11,"output_tokens":2}"""
        val asked =
            """{"served_model":"claude-opus-4-8","fallbacks":[${block(opus, opus48)}],""" +
                """"usage_iterations":[$noModel,$opus48Round]}"""
        val second =
            """{"served_model":"claude-opus-4-8","fallbacks":[${block(opus, opus5)},${block(opus5, opus48)}],""" +
                """"usage_iterations":[${round("message", "claude-opus-5-5-20261101", 13, 3)},$noModel,$opus48Round]}"""
        val sticky =
            """{"served_model":"claude-opus-4-8","fallbacks":[${block(opus5, opus48)}],""" +
                """"usage_iterations":[$noModel,$opus48Round]}"""
        val unreadable = mapOf(main(opus48) to served.copy(unreadableMetadata = 1))
        assertAll(
            { assertEquals(mapOf(main(opus48) to served, main() to declined(11, 2)), stats(asked), "asked") },
            { assertEquals(unreadable, stats(second), "second") },
            { assertEquals(unreadable, stats(sticky), "sticky") },
        )
    }

    // What records a fallback: a `fallbacks` array of `fallback` blocks, or a `fallback_message` round.
    // Without one, served_model is the server's (dated) name of the model asked for and is not used.

    @Test
    fun `fallbacks absent, null or empty records no fallback and is readable`() {
        val cells = mapOf("absent" to "", "null" to ""","fallbacks":null""", "[]" to ""","fallbacks":[]""")
        assertAll(
            cells.map { (case, field) ->
                {
                    val metadata = """{"served_model":"claude-opus-5-5-20261101"$field}"""
                    assertEquals(mapOf(main() to served), stats(metadata), case)
                }
            },
        )
    }

    @Test
    fun `fallbacks of any other shape records no fallback and is unreadable`() {
        val shapes =
            listOf(
                "{}",
                "false",
                "0",
                "\"\"",
                "\"default\"",
                "[1]",
                "[{}]",
                "[{\"type\":5}]",
                "[{\"type\":\"text\"}]",
                "[{\"type\":\"fallback\"},{\"type\":\"text\"}]",
            )
        assertAll(
            shapes.map { shape ->
                {
                    val metadata = """{"served_model":"claude-opus-5-5-20261101","fallbacks":$shape}"""
                    assertEquals(mapOf(main() to served.copy(unreadableMetadata = 1)), stats(metadata), shape)
                }
            },
        )
    }

    @Test
    fun `a fallbacks array of fallback blocks records one, with or without from and to`() {
        val metadata = """{"served_model":"claude-opus-4-8","fallbacks":[{"type":"fallback"}]}"""
        assertEquals(mapOf(main(opus48) to served), stats(metadata))
    }

    @Test
    fun `fallbacks out of shape next to a fallback_message round still records the fallback, as unreadable`() {
        val metadata = """{"served_model":"claude-opus-4-8","fallbacks":false,"usage_iterations":[$opus48Round]}"""
        assertEquals(mapOf(main(opus48) to served.copy(unreadableMetadata = 1)), stats(metadata))
    }
}
