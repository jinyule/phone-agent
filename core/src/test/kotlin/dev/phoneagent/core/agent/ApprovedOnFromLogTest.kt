@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.PolicySamples.sendCard
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.ExecutionRead
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ConfirmResult
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.ApprovalDecided
import dev.phoneagent.core.session.PolicyRejudged
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ScreenObserved
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.testing.ScriptedScreen.Companion.snapshotOf
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * What a re-check compares with (`PolicyContext.approvedOn`) is what the log says: the judgment
 * that asked for the card the user approved, with the screen it was judged on and the intent it
 * recorded (ADR core-contracts §25). Derived here from the log alone, it equals what the gate
 * passed; and the call's action, judged again at execution, is judged in the context of the
 * re-check that allowed it, on that re-check's S'.
 */
class ApprovedOnFromLogTest {
    private val c1 = ToolCallId("c1")

    /**
     * For each `policy/verdict` of [call] in [records], what the log says it was to compare with:
     * the judgment that asked for the latest card approved before it (`approval/asked`, then
     * `approval/decided` APPROVED), as the screen last observed before that judgment and the
     * intent it recorded; `null` before any approval.
     */
    private fun approvedOnInLog(
        records: List<SessionRecord>,
        call: ToolCallId,
    ): List<JudgedRead?> {
        val derived = mutableListOf<JudgedRead?>()
        var observed: ScreenSnapshot? = null
        var lastJudged: JudgedRead? = null
        val asked = HashMap<PromptId, JudgedRead?>()
        var approved: JudgedRead? = null
        for (record in records) {
            when (val event = record.event) {
                is ScreenObserved -> {
                    observed = event.snapshot
                }

                is PolicyVerdictRecorded -> {
                    if (event.callId == call) {
                        derived += approved
                        lastJudged = JudgedRead(observed, event.intent)
                    }
                }

                is ApprovalAsked -> {
                    if (event.card.callId == call) asked[event.promptId] = lastJudged
                }

                is ApprovalDecided -> {
                    if (event.result == ConfirmResult.APPROVED &&
                        event.promptId in asked
                    ) {
                        approved = asked[event.promptId]
                    }
                }

                else -> {}
            }
        }
        return derived
    }

    @Test
    fun `the re-checks and the execution compare with what the log says the approved card was asked on`() =
        runTest {
            val changed = sendCard.copy(target = "小王 (新)")
            val policy =
                ScriptedPolicy(Verdict.Allow, Verdict.Confirm(sendCard), Verdict.Confirm(changed), Verdict.Allow)
            val screen = ScriptedScreen(snapshotOf("s1"), snapshotOf("s2"), snapshotOf("s3"))
            screen.reads.addLast(snapshotOf("e1"))
            val look =
                FakeTool("look") { _, ctx ->
                    ctx.screen!!.snapshot()
                    ToolResult.ok("看到了")
                }
            val send =
                FakeTool("send", RiskClass.OUTWARD) { _, ctx ->
                    ctx.screen!!.act(UiAction.Key(SystemKey.BACK), on = SnapshotId("s1"), judged = null)
                    ToolResult.ok("发了")
                }
            val model =
                FakeChatModel()
                    .calls(call("c0", "look"))
                    .calls(call("c1", "send"))
                    .answers("好了")
            val harness = LoopHarness(this, model, listOf(look, send), policy, screen = screen)
            val loop = harness.start()
            loop.followup(text("看了再发"))
            val first = loop.approveNext()
            loop.approveNext(after = first)
            loop.awaitPhase(Phase.Done)

            val records = harness.records()
            val gate = policy.contexts.drop(1)
            assertEquals(listOf("s1", "s2", "s3"), gate.map { it.screen?.id?.value }, "planned on s1, then S' twice")
            val derived = approvedOnInLog(records, c1)
            assertEquals(
                listOf("s1", "s2"),
                derived.drop(1).map { it?.screen?.id?.value },
                "what each card was asked on",
            )
            assertEquals(gate.map { it.approvedOn }, derived)

            val execution = policy.executions.single()
            val rejudged = records.map { it.event }.filterIsInstance<PolicyRejudged>().single()
            val allowed = records.last { (it.event as? PolicyVerdictRecorded)?.callId == c1 }
            assertEquals(allowed.seq, rejudged.verdictSeq, "judged again against the re-check's Allow")
            val allowedIntent = (allowed.event as PolicyVerdictRecorded).intent
            assertEquals(
                ExecutionRead(gate.last().screen, allowedIntent, TouchMatch.EXACT),
                execution.execution,
                "B compares with the S' it was allowed on and the intent recorded there",
            )
            assertEquals(
                "s3",
                execution.execution
                    ?.judged
                    ?.id
                    ?.value,
            )
            assertEquals(rejudged.snapshot, execution.screen, "judged on the port's read E, as recorded")
            assertEquals(derived.last(), execution.approvedOn)
            assertEquals("e1", rejudged.snapshot.id.value)
        }
}
