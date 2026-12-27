@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.LoopHarness
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.PolicySamples.sendCard
import dev.phoneagent.core.agent.ScriptedPolicy
import dev.phoneagent.core.agent.StaleSamples
import dev.phoneagent.core.agent.StaleSamples.C1
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.approveNext
import dev.phoneagent.core.agent.awaitPhase
import dev.phoneagent.core.agent.awaitPrompt
import dev.phoneagent.core.agent.awaitStopped
import dev.phoneagent.core.agent.staleRun
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.screen.ScreenAnalyzer
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.ScriptedScreen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * [staleBeforeCards]: which calls the port answered stale before a card, read off the log alone,
 * here off the logs of real runs; [ReplayScreen] giving those answers again; and the recording's
 * port ([FactRecorder]) asking its device, without keeping the answer.
 */
class StaleBeforeCardsTest {
    @Test
    fun `a call answered stale before its first card`() =
        runTest {
            val screen =
                ScriptedScreen(
                    ScriptedScreen.snapshotOf("s1"),
                ).apply { staleAnswers += StaleReason.UNRELIABLE }
            val run = staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), screen)
            run.loop.awaitPhase(Phase.Done)

            assertEquals(
                mapOf(C1 to StaleBeforeCard(0, StaleReason.UNRELIABLE)),
                staleBeforeCards(run.harness.records()),
            )
        }

    @Test
    fun `a call answered stale before the card shown again after the re-check`() =
        runTest {
            val screen =
                ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply {
                    staleAnswers += null
                    staleAnswers += StaleReason.ROW_CHANGED
                }
            val run =
                staleRun(
                    ScriptedPolicy(Verdict.Confirm(sendCard), Verdict.Confirm(sendCard.copy(target = "小李"))),
                    screen,
                )
            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            assertEquals(
                mapOf(C1 to StaleBeforeCard(1, StaleReason.ROW_CHANGED)),
                staleBeforeCards(run.harness.records()),
            )
        }

    @Test
    fun `a call stopped while its card is shown has no result, and is none`() =
        runTest {
            val run =
                staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), ScriptedScreen(ScriptedScreen.snapshotOf("s1")))
            run.loop.awaitPrompt()
            run.loop.stop(StopCause.USER)
            run.loop.awaitStopped()
            advanceUntilIdle()

            assertEquals(emptyMap<ToolCallId, StaleBeforeCard>(), staleBeforeCards(run.harness.records()))
        }

    @Test
    fun `calls refused without a stale reason are none`() =
        runTest {
            // Unattended: the port is not asked and the card is unavailable.
            val unattended =
                staleRun(
                    ScriptedPolicy(Verdict.Confirm(sendCard)),
                    ScriptedScreen(ScriptedScreen.snapshotOf("s1")).apply { staleAnswers += StaleReason.MOVED },
                    settings = LoopHarness.UNATTENDED,
                )
            unattended.loop.awaitPhase(Phase.Done)
            assertEquals(emptyMap<ToolCallId, StaleBeforeCard>(), staleBeforeCards(unattended.harness.records()))

            // Attended and rejected.
            val rejected =
                staleRun(ScriptedPolicy(Verdict.Confirm(sendCard)), ScriptedScreen(ScriptedScreen.snapshotOf("s1")))
            rejected.loop.answer(rejected.loop.awaitPrompt().promptId!!, UserReply.Reject)
            rejected.loop.awaitPhase(Phase.Done)
            assertEquals(emptyMap<ToolCallId, StaleBeforeCard>(), staleBeforeCards(rejected.harness.records()))
        }

    @Test
    fun `a call that ran and was answered stale by its action is none`() =
        runTest {
            val run =
                staleRun(
                    ScriptedPolicy(Verdict.Confirm(sendCard), Verdict.Allow),
                    ScriptedScreen(ScriptedScreen.snapshotOf("s1")),
                    run = { _, _ -> StaleSamples.stale(StaleReason.MOVED) },
                )
            run.loop.approveNext()
            run.loop.awaitPhase(Phase.Done)

            assertEquals(StaleSamples.stale(StaleReason.MOVED), run.result(), "the result names a stale reason")
            assertEquals(emptyMap<ToolCallId, StaleBeforeCard>(), staleBeforeCards(run.harness.records()))
        }

    @Test
    fun `replay answers the recorded reason the time after the cards the call showed, and none otherwise`() =
        runTest {
            var current: ToolCallId? = C1
            val screen =
                ReplayScreen(
                    ScriptedScreen.SURFACE,
                    emptyMap(),
                    emptyMap(),
                    ScreenAnalyzer(),
                    mapOf(C1 to StaleBeforeCard(1, StaleReason.ROW_CHANGED)),
                ) { current }
            val on = SnapshotId("s1")
            val answers = List(3) { screen.staleBeforeCheck(StaleSamples.TAP, on, null) }
            assertEquals(listOf(null, StaleReason.ROW_CHANGED, null), answers)

            current = ToolCallId("c2")
            assertEquals(null, screen.staleBeforeCheck(StaleSamples.TAP, on, null), "another call")
            current = null
            assertEquals(null, screen.staleBeforeCheck(StaleSamples.TAP, on, null), "no call")
        }

    @Test
    fun `the recording's port asks its device and keeps no fact of the answer`() =
        runTest {
            val device =
                ScriptedScreen(
                    ScriptedScreen.snapshotOf("s1"),
                ).apply { staleAnswers.addLast(StaleReason.ROW_CHANGED) }
            val recorder = FactRecorder(device, ScreenAnalyzer(), { C1 }, { 0L })
            val answer = recorder.staleBeforeCheck(StaleSamples.TAP, SnapshotId("s1"), SnapshotId("s2"))

            assertEquals(StaleReason.ROW_CHANGED, answer)
            assertEquals(listOf(Triple(StaleSamples.TAP, SnapshotId("s1"), SnapshotId("s2"))), device.staleQuestions)
            assertEquals(emptyList<DeviceFact>(), recorder.facts)
        }
}
