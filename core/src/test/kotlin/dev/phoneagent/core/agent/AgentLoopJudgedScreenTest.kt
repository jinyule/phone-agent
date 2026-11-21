@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.screen.ScreenComponents
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The screen port is told the screen the policy allowed each action on (`ScreenPort.act`'s
 * `judged`): the screen of the call's first verdict, or the S' of the re-check that allowed it.
 * It is not recorded; each test also derives it from the log as `ScreenPort.act` says, and the
 * two must agree.
 */
class AgentLoopJudgedScreenTest {
    private val c1 = ToolCallId("c1")
    private val c2 = ToolCallId("c2")
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val tools = PhaseOneTools.create(ScreenComponents(lexicon = rules.lexicon, vision = false).presenter)

    private fun card(name: String) =
        ConfirmCard(c1, ConfirmReason.OUTWARD, name, target = "小王", pkg = "com.example.chat")

    private fun snapshots(count: Int) = Array(count) { ScriptedScreen.snapshotOf("s${it + 1}") }

    /** Runs [model] on [screen] with [policy] until it is done, approving each of [approvals] cards. */
    private suspend fun TestScope.run(
        model: FakeChatModel,
        screen: ScriptedScreen,
        policy: ScriptedPolicy,
        approvals: Int = 0,
    ): LoopHarness {
        val harness = LoopHarness(this, model, tools = tools, policy = policy, screen = screen)
        val loop = harness.start()
        loop.followup(text("点一下"))
        var prompt: dev.phoneagent.core.ids.PromptId? = null
        repeat(approvals) { prompt = loop.approveNext(prompt) }
        loop.awaitPhase(Phase.Done)
        return harness
    }

    /**
     * The screen [call] was allowed on, as `ScreenPort.act` says the log gives it: when the Allow its
     * `tool/started` names is its first verdict, the newest screen recorded before it, as the policy
     * context derives it; else the `screen/snapshot` recorded under the call between that Allow and
     * the verdict before it (the re-check's S'), or none when no S' was read.
     */
    private fun judgedFromLog(
        records: List<SessionRecord>,
        call: ToolCallId,
    ): SnapshotId? {
        val allow = records.firstNotNullOf { (it.event as? ToolStarted)?.takeIf { s -> s.callId == call } }.verdictSeq
        val asked = records.lastOrNull { it.seq < allow && (it.event as? PolicyVerdictRecorded)?.callId == call }
        return if (asked == null) {
            latestSnapshot(records.filter { it.seq < allow })?.id
        } else {
            records
                .filter { it.seq in asked.seq..allow }
                .firstNotNullOfOrNull { (it.event as? ScreenObserved)?.takeIf { s -> s.callId == call } }
                ?.snapshot
                ?.id
        }
    }

    private suspend fun LoopHarness.assertJudged(
        screen: ScriptedScreen,
        vararg expected: Pair<ToolCallId, String?>,
    ) {
        val ids = expected.map { (_, id) -> id?.let(::SnapshotId) }
        assertEquals(ids, screen.judged, "what the port was told")
        assertEquals(ids, expected.map { (call, _) -> judgedFromLog(records(), call) }, "what the log gives")
    }

    @Test
    fun `a tap by ref is allowed on the screen it names, and the port is told so`() =
        runTest {
            val screen = ScriptedScreen(*snapshots(2))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s1","ref":"e1","reason":"打开"}"""))
                    .answers("好了")

            val harness = run(model, screen, ScriptedPolicy())

            assertEquals(listOf(SnapshotId("s1")), screen.actions.map { it.second })
            harness.assertJudged(screen, c1 to "s1")
        }

    @Test
    fun `a tap at a point on an older screen is allowed on the newest one, not the one it names`() =
        runTest {
            val screen = ScriptedScreen(*snapshots(3))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_observe"))
                    .calls(call("c2", "phone_tap", """{"screen":"s1","x":500,"y":500,"reason":"打开"}"""))
                    .answers("好了")

            val harness = run(model, screen, ScriptedPolicy())

            assertEquals(listOf(SnapshotId("s1")), screen.actions.map { it.second }, "the call names s1")
            harness.assertJudged(screen, ToolCallId("c2") to "s2")
        }

    @Test
    fun `an approved tap is allowed on the re-check's screen`() =
        runTest {
            val screen = ScriptedScreen(*snapshots(3))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s1","ref":"e1","reason":"发送"}"""))
                    .answers("好了")
            val policy = ScriptedPolicy(Verdict.Allow, Verdict.Confirm(card("send")), Verdict.Allow)

            val harness = run(model, screen, policy, approvals = 1)

            assertEquals(listOf(SnapshotId("s1")), screen.actions.map { it.second }, "the call names s1")
            harness.assertJudged(screen, c1 to "s2")
        }

    @Test
    fun `a tap approved twice is allowed on the second re-check's screen`() =
        runTest {
            val screen = ScriptedScreen(*snapshots(4))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s1","ref":"e1","reason":"发送"}"""))
                    .answers("好了")
            val policy =
                ScriptedPolicy(
                    Verdict.Allow,
                    Verdict.Confirm(card("send")),
                    Verdict.Confirm(card("send all")),
                    Verdict.Allow,
                )

            val harness = run(model, screen, policy, approvals = 2)

            harness.assertJudged(screen, c1 to "s3")
        }

    @Test
    fun `a tap approved again after the screen could not be read is allowed on none`() =
        runTest {
            val screen = ScriptedScreen(*snapshots(3))
            val model =
                FakeChatModel()
                    .calls(call("c0", "phone_observe"))
                    .calls(call("c1", "phone_tap", """{"screen":"s1","x":500,"y":500,"reason":"发送"}"""))
                    .answers("好了")
            val policy =
                ScriptedPolicy(
                    Verdict.Allow,
                    Verdict.Confirm(card("send")),
                    Verdict.Confirm(card("send all")),
                    Verdict.Allow,
                )
            val harness = LoopHarness(this, model, tools = tools, policy = policy, screen = screen)
            val loop = harness.start()
            loop.followup(text("点一下"))

            val first = loop.approveNext()
            loop.awaitPrompt(first)
            screen.unavailable = "gone"
            loop.approveNext(first)
            loop.awaitPhase(Phase.Done)

            val reads = harness.records().mapNotNull { (it.event as? ScreenObserved)?.takeIf { o -> o.callId == c1 } }
            assertEquals(
                listOf(SnapshotId("s2")),
                reads.map { it.snapshot.id },
                "only the first re-check read a screen",
            )
            harness.assertJudged(screen, c1 to null)
        }

    @Test
    fun `a key pressed with no screen read is allowed on none`() =
        runTest {
            val screen = ScriptedScreen(*snapshots(1))
            val model =
                FakeChatModel()
                    .calls(call("c1", "phone_key", """{"key":"back","reason":"返回"}"""))
                    .calls(call("c2", "phone_key", """{"key":"back","reason":"再返回"}"""))
                    .answers("好了")

            val harness = run(model, screen, ScriptedPolicy())

            // The first back's read-back is the screen the second one is allowed on.
            harness.assertJudged(screen, c1 to null, c2 to "s1")
        }
}
