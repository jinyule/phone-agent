@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.SessionWriteException
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskLevelChanged
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * The next run of a task takes its log over from a run given up at its stop deadline. It does so
 * at once when that run is stuck in its work or in a flush (no write in flight); a flush that then
 * returns fails, and that run sends nothing, acts on nothing and changes nothing it published. It
 * is refused while that run's reopen of the log is in flight, and takes over once it ended; the
 * reopen then writes nothing, through the store it opened neither. Bounded: every hold is released
 * in a finally, followed by a bounded join.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class AgentLoopTakeoverTest {
    @Test
    fun `a run stuck in a tool past its deadline is taken over at once, and writes nothing after it`() =
        runTest(timeout = TIMEOUT) {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val tool =
                FakeTool("tap", RiskClass.WRITE, timeoutMs = 3_600_000) { _, _ ->
                    entered.complete(Unit)
                    withContext(NonCancellable) { gate.await() }
                    ToolResult.ok("点了")
                }
            val model = FakeChatModel().calls(call("c1", "tap")).answers("好了")
            val harness = LoopHarness(this, model, tools = listOf(tool), config = LoopConfig(stopDeadlineMs = DEADLINE))
            val old = harness.start()
            harness.releasing(gate) {
                old.followup(text("点一下"))
                entered.await()
                runCurrent()
                old.stop(StopCause.USER)
                advanceTimeBy(DEADLINE)
                runCurrent()
                assertEquals(StopEnding.GIVEN_UP, old.ending)

                val next = harness.resume(afterStop = true)
                next.followup(text("接着"))
                runCurrent()
                assertEquals(Phase.Done, next.phase.value)
                val taken = harness.records()

                gate.complete(Unit)
                runCurrent()
                assertEquals(taken, harness.records(), "the tool let go wrote nothing")
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a run stuck in the flush before its request is taken over at once, and sends nothing after it`() =
        runTest(timeout = TIMEOUT) {
            val model = FakeChatModel().answers("好了")
            val harness = LoopHarness(this, model, config = LoopConfig(stopDeadlineMs = DEADLINE))
            val old = harness.start()
            runCurrent()
            val held = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeSync = {
                harness.storage.beforeSync = {}
                held.complete(Unit)
                gate.await()
            }
            harness.releasing(gate) {
                old.followup(text("看一下"))
                held.await()
                old.stop(StopCause.USER)
                advanceTimeBy(DEADLINE)
                runCurrent()
                assertEquals(StopEnding.GIVEN_UP, old.ending)

                val next = harness.resume(afterStop = true)
                next.followup(text("接着"))
                runCurrent()
                assertEquals(Phase.Done, next.phase.value)
                assertEquals(1, model.requests.size, "the next run's request")
                val taken = harness.records()

                gate.complete(Unit)
                runCurrent()
                assertEquals(1, model.requests.size, "the old run sent nothing after its flush")
                assertEquals(taken, harness.records(), "and wrote nothing")
                assertEquals(StopEnding.GIVEN_UP, old.ending)
                assertEquals(Phase.Stopped(StopCause.USER), old.phase.value, "what it published stays")
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a run stuck in the flush before its action is taken over at once, and does not act after it`() =
        runTest(timeout = TIMEOUT) {
            var acted = 0
            val tool = FakeTool("tap", RiskClass.WRITE) { _, _ -> ToolResult.ok("点了").also { acted++ } }
            val model = FakeChatModel().calls(call("c1", "tap")).answers("好了")
            val harness = LoopHarness(this, model, tools = listOf(tool), config = LoopConfig(stopDeadlineMs = DEADLINE))
            val old = harness.start()
            runCurrent()
            val held = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeAppendOf = { bytes ->
                if ("\"type\":\"tool/started\"" in bytes.decodeToString()) {
                    harness.storage.beforeAppendOf = {}
                    harness.storage.beforeSync = {
                        harness.storage.beforeSync = {}
                        held.complete(Unit)
                        gate.await()
                    }
                }
            }
            harness.releasing(gate) {
                old.followup(text("点一下"))
                held.await()
                old.stop(StopCause.USER)
                advanceTimeBy(DEADLINE)
                runCurrent()
                assertEquals(StopEnding.GIVEN_UP, old.ending)
                assertEquals(1, harness.events().only<ToolStarted>().size)

                val next = harness.resume(afterStop = true)
                next.followup(text("接着"))
                runCurrent()
                assertEquals(Phase.Done, next.phase.value)
                val taken = harness.records()

                gate.complete(Unit)
                runCurrent()
                assertEquals(0, acted, "the old run did not act after its flush")
                assertEquals(taken, harness.records(), "and wrote nothing")
                assertEquals(Phase.Stopped(StopCause.USER), old.phase.value)
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a run whose reopen is held past its deadline keeps the next run out, which takes over once it ended`() =
        runTest(timeout = TIMEOUT) {
            val gate = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            val config = LoopConfig(stopDeadlineMs = DEADLINE)
            val harness = LoopHarness(this, FakeChatModel().answers("好了"), config = config)
            val old = harness.start()
            runCurrent()
            harness.storage.beforeAppendOf = { bytes ->
                if ("\"type\":\"step/start\"" in bytes.decodeToString()) {
                    harness.storage.beforeAppendOf = {}
                    harness.storage.appendFailures = 1
                    harness.storage.beforeRead = { path ->
                        if (path == LOG) {
                            harness.storage.beforeRead = {}
                            held.complete(Unit)
                            gate.await()
                        }
                    }
                }
            }
            harness.releasing(gate) {
                old.followup(text("旧的"))
                held.await()
                advanceTimeBy(DEADLINE)
                runCurrent()
                assertEquals(Phase.Stopped(StopCause.ERROR), old.phase.value)
                val atDeadline = harness.records()

                assertThrows<SessionBusyException> { harness.resume(afterStop = true) }
                assertEquals(atDeadline, harness.records(), "the refused resume changed nothing")

                gate.complete(Unit)
                runCurrent()
                assertEquals(atDeadline, harness.records(), "the reopen that ended wrote nothing")
                val next = harness.resume(afterStop = true)
                next.followup(text("新的"))
                runCurrent()
                assertEquals(Phase.Done, next.phase.value)
                next.stop(StopCause.USER)
                runCurrent()
                assertEquals(TaskStopped(StopCause.USER), harness.events().last())
                assertEquals(0, harness.storage.openAppenders, "every store was closed")
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a log fenced while its reopen reads writes nothing through the store that reopen opened`() =
        runTest(timeout = TIMEOUT) {
            val harness = LoopHarness(this)
            val store = SessionStore.create(harness.files, SESSION, TASK, harness.settings, harness.setup.clock)
            val log = LoopLog(harness.setup, store) {}
            val held = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            harness.storage.beforeRead = {
                harness.storage.beforeRead = {}
                held.complete(Unit)
                gate.await()
            }
            val reopen = async { log.reopen() }
            try {
                runCurrent()
                held.await()
                log.abandon()
                gate.complete(Unit)
                runCurrent()
                assertFalse(reopen.await(), "the reopen notices the fence")
                assertThrows<SessionWriteException> { log.append(TaskLevelChanged(SecurityLevel.STANDARD)) }
                assertEquals(listOf(1L), harness.records().map { it.seq }, "nothing was written")
                assertEquals(0, harness.storage.openAppenders, "the store it opened was closed, not used")
            } finally {
                gate.complete(Unit)
                runCurrent()
                reopen.join()
                log.close()
            }
        }

    private companion object {
        val SESSION = LoopHarness.SESSION
        val TASK = LoopHarness.TASK
        const val DEADLINE = 100L
        const val LOG = "sessions/s1/session.jsonl"
        val TIMEOUT = 10.seconds
    }
}
