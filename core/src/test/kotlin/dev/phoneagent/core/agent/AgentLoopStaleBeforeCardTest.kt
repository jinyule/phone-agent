@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.PolicySamples.sendCard
import dev.phoneagent.core.agent.StaleSamples.C1
import dev.phoneagent.core.agent.StaleSamples.ON
import dev.phoneagent.core.agent.StaleSamples.TAP
import dev.phoneagent.core.agent.StaleSamples.stale
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Before a card is shown, the screen port is asked whether it would find the call's action stale
 * before judging it again (phase1 §3.8): when it would, the card is not shown and the call does
 * not run.
 */
class AgentLoopStaleBeforeCardTest {
    @Test
    fun `a call the port would find stale is answered with its stale result, and no card is shown`() =
        runTest {
            val screen =
                ScriptedScreen(
                    ScriptedScreen.snapshotOf("s1"),
                ).apply { staleAnswers += StaleReason.UNRELIABLE }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), screen)
            run.loop.awaitPhase(Phase.Done)

            assertEquals(emptyList<ApprovalAsked>(), run.events<ApprovalAsked>(), "no card")
            assertTrue(run.tool.calls.isEmpty(), "never ran")
            assertEquals(emptyList<ToolStarted>(), run.events<ToolStarted>())
            assertEquals(stale(StaleReason.UNRELIABLE), run.result())
            assertEquals(listOf(Triple(TAP, ON, null)), screen.staleQuestions, "judged on no screen")
            assertTrue(screen.actions.isEmpty(), "nothing made")
        }

    @Test
    fun `the verdict that asked for the card is recorded before the port is asked`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply { staleAnswers += StaleReason.MOVED }
            var recordedWhenAsked: List<PolicyVerdictRecorded>? = null
            lateinit var harness: LoopHarness
            val run =
                staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), screen, onAsked = {
                    recordedWhenAsked = harness.events().only<PolicyVerdictRecorded>()
                }).also { harness = it.harness }
            run.loop.awaitPhase(Phase.Done)

            assertEquals(listOf(Verdict.Confirm(sendCard)), recordedWhenAsked?.map { it.verdict })
            assertEquals(listOf(C1), run.tool.staleAsked.map { it.id })
        }

    @Test
    fun `whatever the tool answers before a card, the call does not run`() =
        runTest {
            // Even a result that says OK stands in for the call: only an Allow runs one.
            val run =
                staleRun(
                    ScriptedPolicy(Verdict.Confirm(sendCard)),
                    ScriptedScreen(ScriptedScreen.snapshotOf("s1")),
                    answer = { _, _ -> ToolResult.ok("not made") },
                )
            run.loop.awaitPhase(Phase.Done)

            assertTrue(run.tool.calls.isEmpty())
            assertEquals(emptyList<ToolStarted>(), run.events<ToolStarted>())
            assertEquals(ToolResult.ok("not made"), run.result())
            assertEquals(emptyList<ApprovalAsked>(), run.events<ApprovalAsked>())
        }

    @Test
    fun `when the port would not find it stale, the card is shown and an approval runs the call`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"))
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard), Verdict.Allow), screen)
            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            assertEquals(1, run.events<ApprovalAsked>().size)
            assertEquals(1, run.tool.calls.size)
            assertEquals(listOf(Triple(TAP, ON, null)), screen.staleQuestions)
            assertEquals(ToolStatus.OK, run.result().status)
        }

    @Test
    fun `before a card shown again, the port is asked on the re-check's screen`() =
        runTest {
            val again = sendCard.copy(target = "小李")
            val screen =
                ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply {
                    staleAnswers += null
                    staleAnswers += StaleReason.ROW_CHANGED
                }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard), Verdict.Confirm(again)), screen)
            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            assertEquals(listOf(sendCard), run.events<ApprovalAsked>().map { it.card }, "the second card is not shown")
            assertEquals(listOf(null, SnapshotId("s1")), screen.staleQuestions.map { it.third })
            assertTrue(run.tool.calls.isEmpty())
            assertEquals(stale(StaleReason.ROW_CHANGED), run.result())
        }

    @Test
    fun `a call refused once its confirmations ran out does not ask the port again`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"))
            val run =
                staleRun(
                    ScriptedPolicy(Verdict.Confirm(sendCard), Verdict.Confirm(sendCard.copy(target = "小李"))),
                    screen,
                    config = LoopConfig(maxReconfirmations = 0),
                )
            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            assertEquals(1, screen.staleQuestions.size, "only before the card that was shown")
            assertEquals(LoopConfig().texts.changedSinceApproval, run.result().text())
        }

    @Test
    fun `an unusable surface cannot tell, and the card is shown`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply { unavailable = "gone" }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), screen)
            // Wherever the task goes from there, the card was shown first.
            advanceUntilIdle()

            assertEquals(1, screen.staleQuestions.size)
            assertEquals(1, run.events<ApprovalAsked>().size)
        }

    @Test
    fun `a port that fails while asked cannot tell, and an approval of the card runs the call`() =
        runTest {
            val failing =
                asked(ScriptedScreen(ScriptedScreen.snapshotOf("s1"))) { throw IllegalStateException("a bug") }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard), Verdict.Allow), failing)
            runCurrent()
            assertEquals(1, run.events<ApprovalAsked>().size, "the card is shown")

            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            assertEquals(1, run.tool.calls.size)
            assertEquals(ToolStatus.OK, run.result().status)
        }

    @Test
    fun `a port whose own timeout runs out while asked cannot tell, and the card is shown`() =
        runTest {
            val timingOut =
                asked(ScriptedScreen(ScriptedScreen.snapshotOf("s1"))) { withTimeout(10) { awaitCancellation() } }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), timingOut)
            advanceTimeBy(11)

            assertEquals(1, run.events<ApprovalAsked>().size)
        }

    @Test
    fun `an answer slower than the re-check timeout counts as none, and the card is shown`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"))
            val slow =
                object : ScreenPort by screen {
                    override suspend fun staleBeforeCheck(
                        action: UiAction,
                        on: SnapshotId?,
                        judged: SnapshotId?,
                    ): StaleReason = awaitCancellation()
                }
            val run =
                staleRun(
                    ScriptedPolicy(Verdict.Confirm(sendCard)),
                    slow,
                    config = LoopConfig(recheckScreenTimeoutMs = 3_000),
                )
            run.loop.awaitPrompt()

            assertEquals(3_000, currentTime)
            assertEquals(1, run.events<ApprovalAsked>().size)
        }

    @Test
    fun `a stop while the port is asked ends the call without a card`() =
        runTest {
            val asked = CompletableDeferred<Unit>()
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1"))
            val hanging =
                object : ScreenPort by screen {
                    override suspend fun staleBeforeCheck(
                        action: UiAction,
                        on: SnapshotId?,
                        judged: SnapshotId?,
                    ): StaleReason {
                        asked.complete(Unit)
                        awaitCancellation()
                    }
                }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), hanging)
            asked.await()
            run.loop.stop(StopCause.USER)
            run.loop.awaitStopped()
            advanceUntilIdle()

            assertEquals(emptyList<ApprovalAsked>(), run.events<ApprovalAsked>())
            assertTrue(run.tool.calls.isEmpty())
            assertEquals(emptyList<ToolStarted>(), run.events<ToolStarted>())
            assertEquals(0L, currentTime, "cut off at once, not by the timeout")
        }

    @Test
    fun `without a screen port the tool is not asked, and the card is shown`() =
        runTest {
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), screen = null)
            run.loop.awaitPrompt()

            assertTrue(run.tool.staleAsked.isEmpty())
            assertEquals(1, run.events<ApprovalAsked>().size)
        }

    @Test
    fun `an unattended task does not ask the port, and the card is refused as unavailable`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply { staleAnswers += StaleReason.MOVED }
            val run =
                staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), screen, settings = LoopHarness.UNATTENDED)
            run.loop.awaitPhase(Phase.Done)

            assertTrue(run.tool.staleAsked.isEmpty())
            assertTrue(screen.staleQuestions.isEmpty())
            assertEquals(LoopConfig().texts.confirmUnavailable, run.result().text())
            assertEquals(ToolStatus.REFUSED, run.result().status)
        }

    @Test
    fun `an allowed call does not ask the port`() =
        runTest {
            val screen = ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply { staleAnswers += StaleReason.MOVED }
            val run = staleRun(ScriptedPolicy(Verdict.Allow), screen)
            run.loop.awaitPhase(Phase.Done)

            assertTrue(run.tool.staleAsked.isEmpty())
            assertTrue(screen.staleQuestions.isEmpty())
            assertEquals(1, run.tool.calls.size)
        }

    /** [port], its answer before a card given by [answer]. */
    private fun asked(
        port: ScreenPort,
        answer: suspend () -> StaleReason?,
    ): ScreenPort =
        object : ScreenPort by port {
            override suspend fun staleBeforeCheck(
                action: UiAction,
                on: SnapshotId?,
                judged: SnapshotId?,
            ): StaleReason? = answer()
        }
}
