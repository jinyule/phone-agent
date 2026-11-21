@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.model.Usage
import dev.phoneagent.core.policy.PolicyEngine
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.policy.rules.Refusal
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.screen.ScreenDiffer
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * An action's result is a diff only against the latest screen the model saw, else the whole page
 * (phase1 §3.8 屏幕判定), on every protocol: the real tools, client pruning at the default keep.
 * The task reads s1 (@e6 张三), then s2…s5 (@e6 李四); the fifth reply reaches the pressure line.
 * Then call c6 acts, and the port answers with s6 (@e6 张三 again, @e7 changed) diffed against the
 * screen c6 names. The real rules let c6 plan only on the newest screen, s5 (`call.stale_screen`),
 * so an older base is checked with a policy that lets every call through: the rule still guards
 * plans the policy lets through on a screen the model did not see last (the re-check after approval).
 */
class LatestScreenDiffTest {
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val tools = PhaseOneTools.create(ScreenComponents(lexicon = rules.lexicon, vision = false).presenter)
    private val s1 = Screens.CHAT.copy(id = SnapshotId("s1"))
    private val later = (2..5).map { n -> Screens.CHAT.copy(id = SnapshotId("s$n"), elements = with("e6", "李四：另一条消息")) }
    private val s6 = Screens.CHAT.copy(id = SnapshotId("s6"), elements = with("e7", "我：十一点"))

    private fun with(
        ref: String,
        name: String,
    ) = Screens.CHAT.elements.map { if (it.ref.value == ref) it.copy(name = name) else it }

    /** Lets every call through, so that c6 can plan on any screen. */
    private val allowAll = PolicyEngine { _, _, _ -> Verdict.Allow }

    private data class Run(
        val harness: LoopHarness,
        val model: FakeChatModel,
        val screen: ScriptedScreen,
    )

    /**
     * Runs the task to its end with c6 = [tool] called with [args] and judged by [policy], the
     * port's diff taken against [base].
     */
    private suspend fun TestScope.acting(
        protocol: ModelProtocol,
        tool: String,
        args: String,
        base: ScreenSnapshot = s1,
        policy: PolicyEngine = allowAll,
    ): Run {
        val model = FakeChatModel(info = FakeChatModel.INFO.copy(protocol = protocol))
        (1..5).forEach { n ->
            val look = call("c$n", "phone_observe", """{"reason":"看"}""")
            model.replies(ChatResponse(listOf(look), StopReason.TOOL_USE, Usage(if (n == 5) 1_000 else 100, 1)))
        }
        model.replies(ChatResponse(listOf(call("c6", tool, args)), StopReason.TOOL_USE, Usage(1_100, 1))).answers("好")
        val outcome =
            ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.CHANGED, s6, ScreenDiffer().diff(base, s6))
        val screen = ScriptedScreen(s1, *later.toTypedArray()).answers(outcome)
        val harness =
            LoopHarness(
                this,
                model,
                tools = tools,
                policy = policy,
                intents = rules.resolver,
                screen = screen,
                // 60 % of 1 667 tokens: the fifth reply crosses it, so the step before c6's request prunes.
                interceptors = Interceptors().withClientPruning(1_667),
                strictReplay = false,
            )
        harness.start().followup(text("看看"))
        advanceUntilIdle()
        assertEquals(emptyList<String>(), harness.replay.mismatches)
        assertEquals(7, harness.replay.checked)
        return Run(harness, model, screen)
    }

    private suspend fun LoopHarness.c6(): ToolResult {
        val events = events()
        assertEquals(
            listOf(Verdict.Allow),
            events.only<PolicyVerdictRecorded>().filter { it.callId.value == "c6" }.map { it.verdict },
            "the policy let c6 act",
        )
        return events.only<ToolResultRecorded>().single { it.callId.value == "c6" }.result
    }

    private fun ChatRequest.results(): List<Part.ToolResult> =
        messages
            .flatMap {
                it.parts
            }.filterIsInstance<Part.ToolResult>()

    /** The last line about @e6 the model reads in this request. */
    private fun ChatRequest.lastE6(): String =
        results()
            .flatMap { it.parts }
            .filterIsInstance<Part.Text>()
            .flatMap { it.text.lines() }
            .last { it.trim().startsWith("@e6 ") || it.contains(" @e6 ") }

    @Test
    fun `a coordinate tap the policy lets through on a pruned screen gets the whole page, Responses`() =
        runTest {
            val (harness, model) =
                acting(ModelProtocol.OPENAI_RESPONSES, "phone_tap", """{"screen":"s1","x":500,"y":300,"reason":"点"}""")

            assertEquals(ScreenForm.PAGE, harness.c6().screenForm)
            val sent = model.requests.last().results()
            assertEquals(listOf(Part.Text(PruneTexts().screenOmitted)), sent.first().parts, "s1's page was pruned")
            val page =
                sent
                    .last()
                    .parts
                    .filterIsInstance<Part.Text>()
                    .joinToString("\n") { it.text }
            assertTrue(page.contains("我：十一点"), page)
            assertTrue(
                model.requests
                    .last()
                    .lastE6()
                    .contains("张三：明天几点到？"),
                page,
            )
        }

    @Test
    fun `a coordinate tap the policy lets through on an older screen gets the whole page, Anthropic`() =
        runTest {
            val (harness, model) =
                acting(
                    ModelProtocol.ANTHROPIC_MESSAGES,
                    "phone_tap",
                    """{"screen":"s1","x":500,"y":300,"reason":"点"}""",
                )

            assertEquals(ScreenForm.PAGE, harness.c6().screenForm)
            assertTrue(
                model.requests
                    .last()
                    .lastE6()
                    .contains("张三：明天几点到？"),
            )
        }

    @Test
    fun `typing without a ref the policy lets through on an older screen gets the whole page`() =
        runTest {
            val (harness, model) =
                acting(ModelProtocol.OPENAI_RESPONSES, "phone_type", """{"screen":"s1","text":"好的","reason":"回复"}""")

            assertEquals(ScreenForm.PAGE, harness.c6().screenForm)
            assertTrue(
                model.requests
                    .last()
                    .lastE6()
                    .contains("张三：明天几点到？"),
            )
        }

    @Test
    fun `a coordinate tap planned on the latest screen still gets the diff against it, real rules`() =
        runTest {
            val (harness, model) =
                acting(
                    ModelProtocol.OPENAI_RESPONSES,
                    "phone_tap",
                    """{"screen":"s5","x":500,"y":300,"reason":"点"}""",
                    base = later.last(),
                    policy = rules.engine,
                )

            val result = harness.c6()
            assertEquals(ScreenForm.DIFF, result.screenForm)
            val diff = (result.content[result.screenPart!!] as Part.Text).text
            assertTrue(diff.startsWith("screen s6 · 与 s5 相比"), diff)
            assertTrue(
                model.requests
                    .last()
                    .lastE6()
                    .contains("张三：明天几点到？"),
                diff,
            )
        }

    @Test
    fun `the real rules refuse a tap by position, typing and scrolling planned on an older screen`() =
        runTest {
            val stale = Verdict.Refuse(Refusal.STALE_SCREEN.reason, Refusal.STALE_SCREEN.hint)
            val calls =
                listOf(
                    "phone_tap" to """{"screen":"s1","x":500,"y":300,"reason":"点"}""",
                    "phone_type" to """{"screen":"s1","text":"好的","reason":"回复"}""",
                    "phone_scroll" to """{"screen":"s4","direction":"down","reason":"往下看"}""",
                )
            // Every run first, then every check, so that each call shows on its own when it is let through.
            val runs =
                calls.map { (tool, args) ->
                    tool to
                        acting(ModelProtocol.OPENAI_RESPONSES, tool, args, policy = rules.engine)
                }
            val seen =
                runs.map { (tool, run) ->
                    Triple(
                        tool,
                        run.harness
                            .events()
                            .only<PolicyVerdictRecorded>()
                            .filter { it.callId.value == "c6" }
                            .map { it.verdict },
                        run.screen.actions.toList(),
                    )
                }
            assertAll(
                seen.flatMap { (tool, verdicts, actions) ->
                    listOf(
                        { assertEquals(listOf<Verdict>(stale), verdicts, tool) },
                        { assertEquals(emptyList<Any>(), actions, "$tool: the device was not touched") },
                    )
                },
            )
        }
}
