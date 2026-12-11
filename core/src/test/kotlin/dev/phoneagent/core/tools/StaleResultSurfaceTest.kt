package dev.phoneagent.core.tools

import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Golden
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.tool.ToolContext
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * The prompt surface of stale results ([PromptSurfaceTest] for the rest): what the model reads
 * when a tap or a swipe is not made because the screen moved on, byte for byte against
 * `src/test/resources/prompt-surface/`.
 */
class StaleResultSurfaceTest {
    private val tools = PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON)).associateBy { it.def.name }

    @Test
    fun `results - every reason a ref went stale`() =
        runTest {
            val text =
                ActionOutcome.StaleReason.entries
                    .map { reason ->
                        val outcome = ActionOutcome(ActionOutcome.Status.StaleRef(reason), ActionOutcome.Effect.UNKNOWN)
                        "$reason\n" + run("phone_tap", """{"screen":"s12","ref":"e7"}""", outcome)
                    }.joinToString("\n\n=====\n\n")
            Golden.assertMatches("results/tap-stale-reasons.expected.txt", text)
        }

    @Test
    fun `results - a tap at a point that something else would take now`() =
        runTest {
            val at = """{"screen":"s12","x":500,"y":300}"""
            val longAt = """{"screen":"s12","x":500,"y":300,"long":true}"""

            fun stale(
                reason: ActionOutcome.StaleReason,
                after: ScreenSnapshot? = null,
            ) = ActionOutcome(ActionOutcome.Status.StaleRef(reason), ActionOutcome.Effect.UNKNOWN, after)
            val text =
                listOf(
                    "MOVED" to run("phone_tap", at, stale(ActionOutcome.StaleReason.MOVED)),
                    "MOVED, a long press, with the latest screen" to
                        run("phone_tap", longAt, stale(ActionOutcome.StaleReason.MOVED, Screens.CHAT)),
                    "FORGOTTEN" to run("phone_tap", at, stale(ActionOutcome.StaleReason.FORGOTTEN)),
                    "KEYBOARD" to run("phone_tap", at, stale(ActionOutcome.StaleReason.KEYBOARD)),
                    "KEYBOARD, with the latest screen" to
                        run("phone_tap", at, stale(ActionOutcome.StaleReason.KEYBOARD, Screens.CHAT)),
                    "COVERED" to run("phone_tap", at, stale(ActionOutcome.StaleReason.COVERED)),
                    "COVERED, with the latest screen" to
                        run("phone_tap", at, stale(ActionOutcome.StaleReason.COVERED, Screens.CHAT)),
                    "REJUDGED" to run("phone_tap", at, stale(ActionOutcome.StaleReason.REJUDGED)),
                    "REJUDGED, with the screen it was judged on again" to
                        run("phone_tap", at, stale(ActionOutcome.StaleReason.REJUDGED, Screens.CHAT)),
                ).joinToString("\n\n=====\n\n") { (name, result) -> "$name\n$result" }
            Golden.assertMatches("results/tap-stale-point.expected.txt", text)
        }

    @Test
    fun `results - a swipe that is stale where it starts`() =
        runTest {
            val swipe = """{"x1":500,"y1":300,"x2":520,"y2":700,"durationMs":300}"""

            fun stale(
                reason: ActionOutcome.StaleReason,
                after: ScreenSnapshot? = null,
            ) = ActionOutcome(ActionOutcome.Status.StaleRef(reason), ActionOutcome.Effect.UNKNOWN, after)
            // The display taking touches otherwise than when the swipe was judged is MOVED too.
            val text =
                listOf(
                    "MOVED" to run("phone_swipe", swipe, stale(ActionOutcome.StaleReason.MOVED)),
                    "MOVED, the display taking touches otherwise, with the latest screen" to
                        run("phone_swipe", swipe, stale(ActionOutcome.StaleReason.MOVED, Screens.CHAT)),
                    "FORGOTTEN" to run("phone_swipe", swipe, stale(ActionOutcome.StaleReason.FORGOTTEN)),
                    "KEYBOARD, with the latest screen" to
                        run("phone_swipe", swipe, stale(ActionOutcome.StaleReason.KEYBOARD, Screens.CHAT)),
                    "COVERED" to run("phone_swipe", swipe, stale(ActionOutcome.StaleReason.COVERED)),
                    "REJUDGED, with the screen it was judged on again" to
                        run("phone_swipe", swipe, stale(ActionOutcome.StaleReason.REJUDGED, Screens.CHAT)),
                ).joinToString("\n\n=====\n\n") { (name, result) -> "$name\n$result" }
            Golden.assertMatches("results/swipe-stale.expected.txt", text)
        }

    private suspend fun run(
        tool: String,
        args: String,
        outcome: ActionOutcome,
    ): String {
        val screen = FakeScreen().apply { onAct = { _, _ -> outcome } }
        val ctx: ToolContext = FakeContext(screen)
        return tools.getValue(tool).execute(call(tool, args), ctx).surface()
    }
}
