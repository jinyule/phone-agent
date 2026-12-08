@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.PolicySamples.sendCard
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.ExecutionRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.PolicyRejudged
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.testing.ScriptedScreen.Companion.snapshotOf
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * An allowed call's action judged again on the screen port's read just before it is made (phase1
 * §3.8 "执行前重新裁定"): c0 (look) reads s1; c1 (tap, WRITE) acts on s1 [taps] times, each time
 * on the next read in `ScriptedScreen.reads`.
 */
class AgentLoopRejudgeTest {
    private val c1 = ToolCallId("c1")
    private val back = UiAction.Key(SystemKey.BACK)
    private val s1 = snapshotOf("s1")
    private val payCard = ConfirmCard(c1, ConfirmReason.SPEND, "pay", target = "¥59.80", pkg = "com.example.chat")

    private class Run(
        val harness: LoopHarness,
        val loop: AgentLoop,
        val policy: ScriptedPolicy,
    ) {
        suspend fun c1(): List<SessionRecord> = harness.records().filter { it.callId() == ToolCallId("c1") }
    }

    private suspend fun TestScope.run(
        policy: ScriptedPolicy,
        vararg reads: String,
        taps: Int = 1,
        match: TouchMatch? = TouchMatch.EXACT,
        port: (ScriptedScreen) -> ScreenPort = { it },
    ): Run {
        val scripted = ScriptedScreen(s1, snapshotOf("s2"))
        reads.forEach { scripted.reads.addLast(snapshotOf(it)) }
        scripted.match = match
        val screen = port(scripted)
        val look =
            FakeTool("look") { _, ctx ->
                ctx.screen!!.snapshot()
                ToolResult.ok("看到了")
            }
        val tap =
            FakeTool("tap", RiskClass.WRITE) { _, ctx ->
                repeat(taps) { ctx.screen!!.act(back, on = SnapshotId("s1"), judged = null) }
                ToolResult.ok("点了")
            }
        val model =
            FakeChatModel()
                .calls(call("c0", "look"))
                .calls(call("c1", "tap"))
                .answers("好了")
        val harness = LoopHarness(this, model, listOf(look, tap), policy, screen = screen)
        val loop = harness.start()
        return Run(harness, loop, policy)
    }

    private fun stale(read: String) =
        ActionOutcome(
            ActionOutcome.Status.StaleRef(StaleReason.REJUDGED),
            ActionOutcome.Effect.UNKNOWN,
            snapshotOf(read),
        )

    @Test
    fun `an action is made only when its read is allowed again, which is recorded first`() =
        runTest {
            val verdicts =
                listOf(
                    Verdict.Allow to true,
                    Verdict.Confirm(payCard) to false,
                    PolicySamples.handOff to false,
                    PolicySamples.refuse to false,
                )
            for ((atExecution, made) in verdicts) {
                val run = run(ScriptedPolicy(Verdict.Allow, Verdict.Allow, atExecution, judgesExecutions = true), "e1")
                run.loop.followup(text("看了再点"))
                run.loop.awaitPhase(Phase.Done)

                val records = run.c1()
                val allowed = records.first()
                assertEquals(PolicyVerdictRecorded::class, allowed.event::class)
                val rejudged = records[1].event as PolicyRejudged
                assertEquals(
                    PolicyRejudged(c1, allowed.seq, snapshotOf("e1"), TouchMatch.EXACT, rejudged.intent, atExecution),
                    rejudged,
                )
                val acted = (records[2].event as ScreenActed).outcome
                assertEquals(if (made) ActionOutcome.Status.Ok else stale("e1").status, acted.status, "$atExecution")
                assertEquals(3, records.size)
                assertEquals(emptyList<ApprovalAsked>(), run.harness.events().filterIsInstance<ApprovalAsked>())
            }
        }

    @Test
    fun `each action is judged in the context of the call's allow, with the screen it was allowed on`() =
        runTest {
            val run = run(ScriptedPolicy(Verdict.Allow, Verdict.Allow, judgesExecutions = true), "e1", "e2", taps = 2)
            run.loop.followup(text("看了再点两次"))
            run.loop.awaitPhase(Phase.Done)

            val contexts = run.policy.contexts
            val allowedIn = contexts[1]
            assertEquals(s1, allowedIn.screen)
            val intent = run.policy.intents[1]
            assertEquals(
                listOf(
                    "e1",
                    "e2",
                ).map {
                    allowedIn.copy(
                        screen = snapshotOf(it),
                        execution = ExecutionRead(s1, intent, TouchMatch.EXACT),
                    )
                },
                contexts.drop(2),
                "neither the call's own start nor its first action changes what it is judged in",
            )
            val seqs = run.c1().map { (it.event as? PolicyRejudged)?.verdictSeq }.filterNotNull()
            assertEquals(List(2) { run.c1().first().seq }, seqs)
        }

    @Test
    fun `how the port found the aim goes into the judgment and its record, exact when it does not say`() =
        runTest {
            val cells =
                listOf(TouchMatch.DIGITS_ONLY, TouchMatch.EXACT, null).associateWith { told ->
                    val run =
                        run(
                            ScriptedPolicy(Verdict.Allow, Verdict.Allow, judgesExecutions = true),
                            "e1",
                            match = told,
                        )
                    run.loop.followup(text("看了再点"))
                    run.loop.awaitPhase(Phase.Done)
                    val rejudged = run.c1().single { it.event is PolicyRejudged }.event as PolicyRejudged
                    run.policy.contexts
                        .last()
                        .execution
                        ?.match to rejudged.match
                }

            assertEquals(
                mapOf(
                    TouchMatch.DIGITS_ONLY to (TouchMatch.DIGITS_ONLY to TouchMatch.DIGITS_ONLY),
                    TouchMatch.EXACT to (TouchMatch.EXACT to TouchMatch.EXACT),
                    null to (TouchMatch.EXACT to TouchMatch.EXACT),
                ),
                cells,
            )
        }

    @Test
    fun `a stop while the judgment at execution is written is thrown to the port instead of an answer`() =
        runTest {
            var answers: Answers? = null
            val run =
                run(
                    ScriptedPolicy(Verdict.Allow, Verdict.Allow, Verdict.Allow, judgesExecutions = true),
                    "e1",
                    port = { Answers(it).also { noted -> answers = noted } },
                )
            run.harness.storage.beforeAppendOf = { bytes ->
                if (bytes.decodeToString().contains("\"policy/rejudged\"")) run.loop.stop(StopCause.USER)
            }
            run.loop.followup(text("看了再点"))
            run.loop.awaitStopped()

            val port = answers!!
            assertEquals(emptyList<Boolean>(), port.answered, "the check threw instead of answering")
            assertEquals(0, port.returned, "the cancellation went on through the port")
            val records = run.c1()
            val rejudged = records.single { it.event is PolicyRejudged }.event as PolicyRejudged
            assertEquals(Verdict.Allow, rejudged.verdict, "written in full")
            val acted = records.single { it.event is ScreenActed }.event as ScreenActed
            assertEquals(ActionOutcome.Status.Failed("did not finish"), acted.outcome.status, "nothing made")
            assertEquals(TaskStopped(StopCause.USER), run.harness.events().last())
        }

    @Test
    fun `an approved call is judged again with its card on the read, and not asked about again`() =
        runTest {
            val policy =
                ScriptedPolicy(
                    Verdict.Allow,
                    Verdict.Confirm(sendCard),
                    Verdict.Allow,
                    Verdict.Confirm(payCard),
                    judgesExecutions = true,
                )
            val run = run(policy, "e1")
            run.loop.followup(text("看了再点"))
            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            val atExecution: PolicyContext = policy.contexts.last()
            assertEquals(sendCard, atExecution.approved)
            assertEquals(snapshotOf("e1"), atExecution.screen)
            assertEquals(SnapshotId("s2"), atExecution.execution?.judged?.id, "the fresh screen it was approved on")
            val records = run.c1()
            val lastAllow = records.last { it.event is PolicyVerdictRecorded }
            assertEquals(Verdict.Allow, (lastAllow.event as PolicyVerdictRecorded).verdict)
            val rejudged = records.single { it.event is PolicyRejudged }.event as PolicyRejudged
            assertEquals(lastAllow.seq to Verdict.Confirm(payCard), rejudged.verdictSeq to rejudged.verdict)
            assertEquals(stale("e1"), (records.last().event as ScreenActed).outcome)
            assertEquals(
                1,
                run.harness
                    .events()
                    .filterIsInstance<ApprovalAsked>()
                    .size,
            )
        }
}

/**
 * [inner], noting what its checks answered ([answered]) and how many of its actions returned
 * ([returned]); a check that threw answers nothing.
 */
private class Answers(
    private val inner: ScreenPort,
) : ScreenPort by inner {
    val answered = mutableListOf<Boolean>()
    var returned = 0
        private set

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome {
        val noted = ActionCheck { read -> check.proceed(read).also { answered += it } }
        return inner.act(action, on, judged, noted).also { returned++ }
    }
}

/** The call of a verdict, a judgment at execution or an action; null for other records. */
private fun SessionRecord.callId(): ToolCallId? =
    when (val e = event) {
        is PolicyVerdictRecorded -> e.callId
        is PolicyRejudged -> e.callId
        is ScreenActed -> e.callId
        else -> null
    }
