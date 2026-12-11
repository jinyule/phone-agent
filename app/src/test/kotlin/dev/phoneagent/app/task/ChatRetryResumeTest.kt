@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // runCurrent

package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.ui.chat.statusLineText
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.ReasoningDropped
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The chat's status row when a request is retried and the chat rebuilds its view from the log: in
 * the next run after one that stopped while a request was retried, and in the same run.
 */
@RunWith(AndroidJUnit4::class)
class ChatRetryResumeTest {
    /**
     * The run stopped past its deadline, its log left with the turn open on a retry; the next run
     * repairs that log and starts working while the chat's read of it still hangs.
     */
    @Test
    fun theNextRunsFirstRequestDoesNotSayTheRetryOfTheRunBefore() =
        runTest(timeout = 10.seconds) {
            val task = FakeTask()
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            tasks.send("first")
            runCurrent()
            val old = task.run
            task.append(TurnStarted(1))
            task.append(command("first"))
            task.append(StepStarted(1, 1))
            task.append(AssistantAttempt(1, ModelErrorKind.OVERLOADED, "provider overloaded"))
            task.append(RequestRetry(2, 500, ModelErrorKind.OVERLOADED))
            old.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertEquals(R.string.chat_model_retrying, statusLineText(tasks.view.value))
            tasks.stop()
            old.phase.value = Phase.Stopped(StopCause.USER)
            runCurrent()

            val read = CompletableDeferred<Unit>()
            task.gate = read
            task.append(StepEnded(1, 1, StepOutcome.FAILED), silently = true)
            task.append(TurnEnded(1, TurnEndReason.FAILED), silently = true)
            task.append(SessionResumed(0), silently = true)
            tasks.send("next")
            runCurrent()
            task.append(TurnStarted(2))
            task.append(command("next"))
            task.append(StepStarted(2, 1))
            task.run.phase.value = Phase.Running(2, 1)
            runCurrent()
            val whileRead = statusLineText(tasks.view.value)
            read.complete(Unit)
            runCurrent()

            assertEquals(R.string.chat_working, whileRead)
            assertEquals(R.string.chat_working, statusLineText(tasks.view.value))
        }

    /**
     * A record's event is lost, so the next one leaves a gap and the chat reads the log again while
     * the same run retries its request: once the read ends, the row says the retry the log holds.
     */
    @Test
    fun aReadAfterAGapInTheSameRunSaysTheRetryTheLogHolds() =
        runTest(timeout = 10.seconds) {
            val task = FakeTask()
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            tasks.send("first")
            runCurrent()
            val run = task.run
            task.append(TurnStarted(1))
            task.append(command("first"))
            task.append(StepStarted(1, 1))
            task.append(AssistantAttempt(1, ModelErrorKind.INVALID_REQUEST, "reasoning rejected"))
            run.phase.value = Phase.Running(1, 1)
            runCurrent()
            assertEquals(R.string.chat_working, statusLineText(tasks.view.value))

            val read = CompletableDeferred<Unit>()
            task.gate = read
            task.append(ReasoningDropped(upToSeq = 3), silently = true)
            task.append(RequestRetry(2, 0, ModelErrorKind.INVALID_REQUEST))
            runCurrent()
            val whileRead = statusLineText(tasks.view.value)
            read.complete(Unit)
            runCurrent()

            assertEquals("the gap started a second read", 2, task.reads)
            assertEquals(listOf(run), task.runs)
            assertEquals(R.string.chat_working, whileRead)
            assertEquals(R.string.chat_model_retrying, statusLineText(tasks.view.value))
        }
}
