@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.policy.rules.Refusal
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.screen.ScreenDiffer
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The loop assembled as the app assembles it: the policy capability ([PolicyRules]: its resolver
 * and engine, the presenter's lexicon) and the phase-1 tools. A screen that cannot be read leaves
 * the policy no screen (`docs/design/phase1-architecture.md` §3.8), and the policy, not the
 * runtime, refuses a screen action then (`call.no_screen`): the device is not touched. Without that
 * rule both runs below would reach the device or the user again.
 */
class AgentLoopRealPolicyTest {
    private val c1 = ToolCallId("c1")
    private val c2 = ToolCallId("c2")
    private val c3 = ToolCallId("c3")
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val tools =
        PhaseOneTools.create(ScreenComponents(lexicon = rules.lexicon, vision = false).presenter)
    private val noScreen = Verdict.Refuse(Refusal.NO_SCREEN.reason, Refusal.NO_SCREEN.hint)

    /** A harness with the real policy and tools, the chat page s12 on [screen], playing [model]. */
    private fun TestScope.assembled(
        model: FakeChatModel,
        screen: ScriptedScreen,
    ): LoopHarness =
        LoopHarness(
            this,
            model,
            tools = tools,
            policy = rules.engine,
            intents = rules.resolver,
            screen = screen,
        )

    private suspend fun LoopHarness.resultOf(id: ToolCallId): ToolResult =
        events().only<ToolResultRecorded>().single { it.callId == id }.result

    private suspend fun LoopHarness.verdictsOf(id: ToolCallId): List<Verdict> =
        events().only<PolicyVerdictRecorded>().filter { it.callId == id }.map { it.verdict }

    @Test
    fun `approving a generic button in a partly read window does not approve the next send`() =
        runTest {
            val chat = Screens.CHAT
            val ok = chat.elements.first().copy(name = "确定", window = 1)
            val dialog = chat.copy(id = SnapshotId("s1"), elements = listOf(ok), partialWindows = setOf(1))
            val fresh = dialog.copy(id = SnapshotId("s2"))
            val screen = ScriptedScreen(dialog, fresh, chat).answers(changed(fresh, chat))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s1","ref":"e1","reason":"确定"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s12","ref":"e10","reason":"发送"}"""))
                    .answers("完成")
            val harness = assembled(model, screen)
            val loop = harness.start()
            loop.followup(text("确认后发消息"))
            val first = loop.approveNext()
            loop.phase.first { it == Phase.Done || (it is Phase.Waiting && it.promptId != first) }

            assertEquals(ToolStatus.OK, harness.resultOf(c1).status)
            val cards = harness.events().only<ApprovalAsked>().map { it.card }
            assertEquals(listOf(c1 to true, c2 to false), cards.map { it.callId to it.unverifiable })
            assertEquals(listOf(ConfirmReason.OUTWARD, ConfirmReason.OUTWARD), cards.map { it.reason })
            assertEquals(1, screen.actions.size)
            assertTrue(loop.answer(loop.awaitPrompt().promptId!!, UserReply.Reject))
            loop.awaitPhase(Phase.Done)
        }

    @Test
    fun `an approved send whose re-check cannot read the screen is refused by the policy, not run`() =
        runTest {
            val screen = ScriptedScreen(Screens.CHAT)
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s12","ref":"e10","reason":"发送"}"""))
                    .answers("发不出去")
            val harness = assembled(model, screen)
            val loop = harness.start()
            loop.followup(text("把消息发出去"))
            val prompt = loop.awaitPrompt().promptId!!
            assertTrue(
                harness
                    .events()
                    .only<ApprovalAsked>()
                    .single()
                    .card.callId == c1,
                "the send asks first",
            )

            screen.unavailable = "display gone"
            assertTrue(loop.answer(prompt, UserReply.Approve))
            advanceUntilIdle()

            assertEquals(noScreen, harness.verdictsOf(c1).last(), "the re-check")
            val result = harness.resultOf(c1)
            assertEquals(ToolStatus.REFUSED, result.status)
            assertEquals(Refusal.NO_SCREEN.hint, result.text())
            assertTrue(harness.events().only<ToolStarted>().none { it.callId == c1 }, "never started")
            assertEquals(emptyList<Any>(), screen.actions, "the device was not touched")
            loop.awaitPhase(Phase.Done)
        }

    @Test
    fun `a tap after a handoff whose look cannot read the screen is refused by the policy, not run`() =
        runTest {
            val (harness, screen) = tapAfterHandoff(readable = false)

            assertEquals(noScreen, harness.verdictsOf(c2).single())
            assertEquals(ToolStatus.REFUSED, harness.resultOf(c2).status)
            assertTrue(harness.events().only<ToolStarted>().none { it.callId == c2 }, "never started")
            assertEquals(emptyList<Any>(), screen.actions, "the device was not touched")
        }

    @Test
    fun `the same tap runs when the look after the handoff reads the screen`() =
        runTest {
            // The control: it is the missing screen alone that stops the tap.
            val (harness, screen) = tapAfterHandoff(readable = true)

            assertEquals(listOf<Verdict>(Verdict.Allow), harness.verdictsOf(c2))
            assertEquals(ToolStatus.OK, harness.resultOf(c2).status)
            assertEquals(1, screen.actions.size)
        }

    @Test
    fun `a tap by position plans on the screen the last result names, and an older one is refused`() =
        runTest {
            val s12 = Screens.CHAT
            val s13 =
                s12.copy(
                    id = SnapshotId("s13"),
                    elements = s12.elements.map { if (it.ref.value == "e7") it.copy(name = "我：十一点") else it },
                )
            val s14 = s13.copy(id = SnapshotId("s14"))
            val screen =
                ScriptedScreen(s12)
                    .answers(changed(s12, s13))
                    .answers(changed(s13, s14))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s12","x":500,"y":300,"reason":"点"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s12","x":500,"y":300,"reason":"再点"}"""))
                    .calls(call("c3", "phone_tap", """{"screen":"s13","x":500,"y":300,"reason":"再点"}"""))
                    .answers("点好了")
            val harness = assembled(model, screen)
            harness.start().followup(text("点两下"))
            advanceUntilIdle()

            val first = harness.resultOf(c1)
            val shown = (first.content[first.screenPart!!] as Part.Text).text
            assertTrue(shown.startsWith("screen s13 "), shown)
            val stale = Verdict.Refuse(Refusal.STALE_SCREEN.reason, Refusal.STALE_SCREEN.hint)
            assertEquals(listOf<Verdict>(stale), harness.verdictsOf(c2), "the screen before the one c1 showed")
            assertEquals(listOf<Verdict>(Verdict.Allow), harness.verdictsOf(c3), "the screen c1 showed")
            assertEquals(
                listOf(SnapshotId("s12"), SnapshotId("s13")),
                screen.actions.map { it.second },
                "c1 and c3 ran",
            )
        }

    private fun changed(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ): ActionOutcome =
        ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.CHANGED, after, ScreenDiffer().diff(before, after))

    /**
     * c0 observes s12, c1 hands off to log in (main-display mode: no move), the user finishes;
     * unless [readable], the look after the handoff fails. Then c2 taps 返回 (e1) on s12.
     */
    private suspend fun TestScope.tapAfterHandoff(readable: Boolean): Pair<LoopHarness, ScriptedScreen> {
        val screen = ScriptedScreen(Screens.CHAT)
        val model =
            FakeChatModel()
                .calls(call("c0", "phone_observe"))
                .calls(call("c1", "hand_to_user", """{"kind":"login","reason":"请登录"}"""))
                .calls(call("c2", "phone_tap", """{"screen":"s12","ref":"e1","reason":"返回"}"""))
                .answers("好了")
        val harness = assembled(model, screen)
        val loop = harness.start()
        loop.followup(text("登录以后返回"))
        val prompt = loop.awaitPrompt().promptId!!
        if (!readable) screen.unavailable = "display gone"
        assertTrue(loop.answer(prompt, UserReply.HandoffDone))
        advanceUntilIdle()
        assertEquals(ToolStatus.OK, harness.resultOf(c1).status, "handed back")
        loop.awaitPhase(Phase.Done)
        return harness to screen
    }
}
