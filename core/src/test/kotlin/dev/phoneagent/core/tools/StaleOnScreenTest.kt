package dev.phoneagent.core.tools

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.tool.StaleQuery
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `Tool.staleOnScreen` of the screen action tools: before a card, the result the tool gives for the
 * stale outcome the port foresees is the very one its execution gives for that outcome.
 */
class StaleOnScreenTest {
    private val tools = PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON)).associateBy { it.def.name }

    @Test
    fun `the port's stale reason gives the result execution gives for it, by ref, at a point and for a swipe`() =
        runTest {
            val cases =
                listOf(
                    "phone_tap" to """{"screen":"s12","ref":"e7"}""",
                    "phone_tap" to """{"screen":"s12","x":500,"y":300}""",
                    "phone_tap" to """{"screen":"s12","x":500,"y":300,"long":true}""",
                    "phone_swipe" to """{"x1":500,"y1":300,"x2":520,"y2":700,"durationMs":300}""",
                    "phone_type" to """{"screen":"s12","ref":"e7","text":"明天见","submit":true}""",
                )
            for ((name, args) in cases) {
                for (reason in StaleReason.entries - StaleReason.REJUDGED) {
                    val asked = mutableListOf<Pair<UiAction, SnapshotId?>>()
                    val query = StaleQuery { action, on -> reason.also { asked += action to on } }
                    val before = tools.getValue(name).staleOnScreen(call(name, args), query)
                    assertEquals(executed(name, args, reason), before, "$name $args $reason")
                    assertEquals(1, asked.size, "$name $args")
                    assertEquals(planned(name, args), asked.single(), "$name $args")
                }
            }
        }

    @Test
    fun `no stale reason gives no result`() =
        runTest {
            val none =
                tools
                    .getValue(
                        "phone_tap",
                    ).staleOnScreen(call("phone_tap", """{"screen":"s12","ref":"e7"}""")) { _, _ -> null }
            assertNull(none)
        }

    @Test
    fun `arguments it cannot read give no result, and the port is not asked`() =
        runTest {
            var asked = false
            val query = StaleQuery { _, _ -> StaleReason.MOVED.also { asked = true } }
            val result = tools.getValue("phone_tap").staleOnScreen(call("phone_tap", """{"screen":"s12"}"""), query)
            assertNull(result)
            assertTrue(!asked)
        }

    @Test
    fun `a tool that makes no action on the screen gives no result`() =
        runTest {
            var asked = false
            val query = StaleQuery { _, _ -> StaleReason.MOVED.also { asked = true } }
            assertNull(tools.getValue("phone_observe").staleOnScreen(call("phone_observe", "{}"), query))
            assertTrue(!asked)
        }

    /** The result [name]'s execution gives when the port answers its action stale for [reason], no screen after. */
    private suspend fun executed(
        name: String,
        args: String,
        reason: StaleReason,
    ): ToolResult {
        val outcome = ActionOutcome(ActionOutcome.Status.StaleRef(reason), ActionOutcome.Effect.UNKNOWN)
        val screen = FakeScreen().apply { onAct = { _, _ -> outcome } }
        return tools.getValue(name).execute(call(name, args), FakeContext(screen))
    }

    /** The action [name]'s execution sends for [args], and the snapshot it names. */
    private suspend fun planned(
        name: String,
        args: String,
    ): Pair<UiAction, SnapshotId?> {
        var sent: Pair<UiAction, SnapshotId?>? = null
        val screen =
            FakeScreen().apply {
                onAct = { action, on ->
                    sent = action to on
                    ActionOutcome(ActionOutcome.Status.StaleRef(StaleReason.MOVED), ActionOutcome.Effect.UNKNOWN)
                }
            }
        tools.getValue(name).execute(call(name, args), FakeContext(screen))
        return sent!!
    }
}
