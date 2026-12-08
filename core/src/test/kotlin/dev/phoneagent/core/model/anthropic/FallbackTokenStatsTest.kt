package dev.phoneagent.core.model.anthropic

import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.awaitPhase
import dev.phoneagent.core.agent.text
import dev.phoneagent.core.model.anthropic.Kit.enqueueSse
import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.core.session.TokenTally
import dev.phoneagent.core.session.tokenStats
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText

/**
 * [tokenStats] of replies a server-side fallback served, through the real Anthropic adapter and
 * loop (review PC2): counted for the model that served them, the declined rounds for theirs.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FallbackTokenStatsTest {
    private val dir = Path.of("src/test/resources/wire/anthropic")

    /** The main-conversation tallies, by model, of one task answered by [fixtures] in turn. */
    private suspend fun TestScope.stats(vararg fixtures: String): Map<String, TokenTally> =
        Kit.loopbackServer().use { server ->
            for (fixture in fixtures) server.enqueueSse(dir.resolve(fixture).readText())
            // No request deadline: the real socket reads leave the test scheduler idle, so virtual
            // time would jump to any deadline while a reply is still on its way.
            val harness =
                LoopHarness(
                    this,
                    FakeChatModel(),
                    config = LoopConfig(modelRequestDeadlineMs = null),
                    observe = { Kit.model(server) },
                )
            val loop = harness.start()
            loop.followup(text("天气"))
            loop.awaitPhase(Phase.Done)
            val stats = tokenStats(harness.records())
            assertEquals(setOf(RequestKind.MAIN), stats.keys.map { it.kind }.toSet(), fixtures.first())
            stats.mapKeys { (key, _) -> key.model.value }
        }

    @Test
    fun `a fallback before any output of the served model`() =
        runTest {
            assertEquals(
                mapOf(
                    "claude-opus-5" to TokenTally(reported = 1, inputTokens = 25, outputTokens = 10),
                    "claude-opus-5-5" to
                        TokenTally(declinedRounds = 1, declinedInputTokens = 25, declinedOutputTokens = 10),
                ),
                stats("fallback-unknown-before.sse"),
            )
        }

    @Test
    fun `a fallback in the middle of the output`() =
        runTest {
            assertEquals(
                mapOf(
                    "claude-opus-5" to TokenTally(reported = 1, inputTokens = 25, outputTokens = 18),
                    "claude-opus-5-5" to
                        TokenTally(declinedRounds = 1, declinedInputTokens = 25, declinedOutputTokens = 12),
                ),
                stats("fallback-midstream.sse"),
            )
        }

    @Test
    fun `two fallbacks in a row`() =
        runTest {
            // The served model calls a tool the harness does not have; text.sse answers the next request.
            // Each declined hop is a message round of its own model, as the documentation lists a chain.
            assertEquals(
                mapOf(
                    "claude-opus-4-8" to TokenTally(reported = 1, inputTokens = 25, outputTokens = 10),
                    "claude-opus-5-5" to
                        TokenTally(
                            reported = 1,
                            inputTokens = 25,
                            outputTokens = 15,
                            declinedRounds = 1,
                            declinedInputTokens = 25,
                            declinedOutputTokens = 10,
                        ),
                    "claude-opus-5" to
                        TokenTally(declinedRounds = 1, declinedInputTokens = 25, declinedOutputTokens = 10),
                ),
                stats("fallback-twice.sse", "text.sse"),
            )
        }

    @Test
    fun `sticky routing to a fallback model that declined`() =
        runTest {
            // The model asked for never ran: no row for it.
            assertEquals(
                mapOf(
                    "claude-opus-4-8" to TokenTally(reported = 1, inputTokens = 25, outputTokens = 15),
                    "claude-opus-5" to
                        TokenTally(declinedRounds = 1, declinedInputTokens = 30, declinedOutputTokens = 0),
                ),
                stats("fallback-sticky-declined.sse"),
            )
        }

    @Test
    fun `sticky routing to a fallback model that served`() =
        runTest {
            // No decline and no fallback block: the one round, a fallback message, names the model that served.
            assertEquals(
                mapOf("claude-opus-5" to TokenTally(reported = 1, inputTokens = 25, outputTokens = 15)),
                stats("fallback-sticky.sse"),
            )
        }

    @Test
    fun `a fallback before any output, with no rounds listed`() =
        runTest {
            assertEquals(
                mapOf("claude-opus-5" to TokenTally(reported = 1, inputTokens = 25, outputTokens = 15)),
                stats("fallback-pre-output.sse"),
            )
        }
}
