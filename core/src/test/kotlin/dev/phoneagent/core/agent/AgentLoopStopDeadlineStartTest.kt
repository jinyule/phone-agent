@file:OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The stop deadline counts from the moment the stop was claimed or the scope cancelled, not from
 * when the code that waits for it gets to run: the dispatch that wakes it up is held back here, and
 * the runtime still shows [Phase.Stopped] at the deadline. Bounded: a wait left hanging fails the
 * test instead of the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopStopDeadlineStartTest {
    /**
     * Dispatches like the test dispatcher, in virtual time, except that once [holdNext] is set the
     * next block it is given runs [lagMs] later.
     */
    private class LaggingDispatcher(
        private val test: TestScope,
        private val lagMs: Long,
        private val inner: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler),
    ) : CoroutineDispatcher(),
        Delay by (inner as Delay) {
        var holdNext = false

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (!holdNext) return inner.dispatch(context, block)
            holdNext = false
            test.launch {
                // Qualified: inside a Delay, the bare name is the interface's own method.
                kotlinx.coroutines.delay(lagMs)
                inner.dispatch(context, block)
            }
        }
    }

    /**
     * An idle loop whose closing log hangs; [stopping] stops it while the first dispatch after it
     * lags by [LAG_MS]; [expected] must show exactly at the deadline counted from that moment.
     */
    private fun stoppedAtTheDeadline(
        expected: StopCause,
        stopping: (AgentLoop, Job) -> Unit,
    ) = runTest(timeout = TIMEOUT) {
        val harness = LoopHarness(this, config = LoopConfig(stopDeadlineMs = DEADLINE))
        val dispatcher = LaggingDispatcher(this, LAG_MS)
        val owner = SupervisorJob(backgroundScope.coroutineContext.job)
        val scope = CoroutineScope(owner + dispatcher)
        val loop = AgentLoop.start(harness.setup, LoopHarness.SESSION, harness.settings, scope)
        val close = CompletableDeferred<Unit>()
        harness.storage.beforeClose = { close.await() }
        try {
            runCurrent()
            val from = currentTime
            dispatcher.holdNext = true
            stopping(loop, owner)
            advanceTimeBy(from + DEADLINE - 1 - currentTime)
            runCurrent()
            assertFalse(loop.phase.value is Phase.Stopped, "1 ms before the deadline: ${loop.phase.value}")
            advanceTimeBy(1)
            runCurrent()
            assertEquals(Phase.Stopped(expected), loop.phase.value, "at the deadline, though its wait ran late")
        } finally {
            close.complete(Unit)
            owner.cancel()
            withTimeout(JOIN_MS) { owner.join() }
        }
    }

    @Test
    fun `the deadline counts from the stop, not from when its wait runs`() =
        stoppedAtTheDeadline(StopCause.USER) { loop, _ -> loop.stop(StopCause.USER) }

    @Test
    fun `the deadline counts from the scope's cancellation, not from when its wait runs`() =
        stoppedAtTheDeadline(StopCause.SHUTDOWN) { _, owner -> owner.cancel() }

    private companion object {
        const val DEADLINE = 100L
        const val LAG_MS = 40L
        const val JOIN_MS = 2_000L
        val TIMEOUT = 10.seconds
    }
}
