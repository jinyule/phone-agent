package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.testing.FakeTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A pause counts from the moment it is asked for, before it has the tasks' lock: a call that gets
 * the lock after that is answered paused, also one that waited for the lock before the pause was
 * asked for; only the call holding the lock then goes on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClientPauseAskedTest {
    private val texts = ClientTexts()
    private val first = FakeTool("test_first")
    private val second = FakeTool("test_second")

    private fun TestScope.rig() = ClientRig(this, listOf(first, second))

    private companion object {
        /** Longer than a stopped run of these tests takes to end, in virtual time. */
        const val STOP_WAIT_MS = 5_000L
    }

    /** [call]'s answer, which must be there already, without virtual time passing. */
    private suspend fun TestScope.answeredNow(call: ClientCall): ClientAnswer {
        val answer = async { call.answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    private fun ClientAnswer.text(): String =
        assertInstanceOf(ClientAnswer.Result::class.java, this).result.content.joinToString("") {
            (it as ContentBlock.Text).text
        }

    /** Holds the first opening in the launcher, with the lock, until the returned gate opens. */
    private fun ClientRig.holdingTheFirstOpening(slotTakenForIt: Boolean = false): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        var asked = 0
        onLaunch = {
            if (++asked == 1) gate.await()
            slotTaken = asked == 1 && slotTakenForIt
        }
        return gate
    }

    @Test
    fun `a call waiting for the lock as a pause is asked for opens no task once the holder opened none`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening(slotTakenForIt = true)
            val holder = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_second", 2)) }
            val pause = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            assertFalse(waiting.isCompleted, "waits for the lock")
            assertFalse(pause.isCompleted, "waits for the lock behind the call")

            gate.complete(Unit)
            runCurrent()
            assertTrue(pause.isCompleted)
            assertEquals(emptyList<ClientLaunch>(), rig.launches, "no task opened")
            assertEquals(texts.paused, answeredNow(waiting.await()).text(), "refused as the pause was asked for")
            assertEquals(texts.paused, answeredNow(holder.await()).text(), "no slot, and a pause asked for")
            assertEquals(null, rig.tasks.openTask)
            assertTrue(second.calls.isEmpty())
            assertTrue(rig.tasks.paused.value)
        }

    @Test
    fun `a call waiting for the lock as a pause is asked for does not enter the task the holder opened`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val holder = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_second", 2)) }
            async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }

            gate.complete(Unit)
            runCurrent()
            assertEquals(1, rig.launches.size, "the call holding the lock opened its task")
            assertInstanceOf(QueuedCall::class.java, holder.await(), "and is queued in it")
            val refused = waiting.await()
            assertFalse(refused is QueuedCall, "refused before it is queued in the task")
            assertEquals(texts.paused, answeredNow(refused).text(), "as the pause was asked for")
            assertTrue(second.calls.isEmpty(), "never ran")
            assertEquals(null, rig.tasks.openTask, "the pause ended the task")
            assertTrue(rig.tasks.paused.value)
        }

    @Test
    fun `allow supersedes a pause waiting for the task lock`() =
        runTest {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val pause = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            assertTrue(rig.tasks.pausePending)
            assertFalse(pause.isCompleted)

            rig.tasks.allow()
            assertFalse(rig.tasks.pausePending, "allow withdraws the pending request before the lock is free")
            gate.complete(Unit)
            runCurrent()

            assertTrue(pause.isCompleted)
            assertFalse(rig.tasks.paused.value)
            assertFalse(rig.tasks.pausePending)
            assertEquals(1L, rig.tasks.pauseRequests)
            answeredNow(opening.await())
            assertEquals(1, first.calls.size)
        }

    @Test
    fun `allow withdraws every stop's pause waiting for the task lock`() =
        runTest {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val older = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            val newer = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause(PauseSource.STOP) }
            assertTrue(rig.tasks.pausePending)

            rig.tasks.allow()
            assertFalse(rig.tasks.pausePending, "both withdrawn before the lock is free")
            gate.complete(Unit)
            runCurrent()

            assertTrue(older.isCompleted)
            assertTrue(newer.isCompleted)
            assertFalse(rig.tasks.paused.value)
            assertFalse(rig.tasks.pausePending)
            assertEquals(2L, rig.tasks.pauseRequests)
            answeredNow(opening.await())
            assertEquals(1, first.calls.size, "the call ran as usual")
        }

    @Test
    fun `allow does not withdraw a command's pause, so the run its asker stops next ends under the pause`() =
        runTest(timeout = 20.seconds) {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            // The phone takes over for a command: the pause is asked for and waits for the lock.
            val pause = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause(PauseSource.COMMAND) }
            val stops = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }

            rig.tasks.allow()
            assertTrue(rig.tasks.pausePending, "the command's pause is still asked for")
            assertEquals(2L, rig.tasks.pauseRequests)
            gate.complete(Unit)
            runCurrent()

            assertTrue(pause.isCompleted)
            assertTrue(stops.isCompleted, "the stop's pause asked for with it was withdrawn")
            assertTrue(rig.tasks.paused.value, "the command's pause went through")
            assertFalse(rig.tasks.pausePending)
            assertEquals(texts.paused, answeredNow(opening.await()).text(), "the pause answered the queued call")
            assertTrue(first.calls.isEmpty(), "which never ran")
            // The asker goes on as the phone does: stops the shown run itself and waits for it.
            val run = checkNotNull(rig.tasks.latest.value)
            run.stop(StopCause.USER)
            withTimeout(STOP_WAIT_MS) { run.phase.first { it is Phase.Stopped } }
            runCurrent()
            assertEquals(null, rig.tasks.openTask, "the task ended")
            assertTrue(rig.tasks.paused.value)

            rig.tasks.allow()
            assertFalse(rig.tasks.pausePending, "nothing is kept of a pause that went through")
            answeredNow(rig.tasks.submit(call("test_second", 2)))
            assertEquals(1, second.calls.size, "allowed again after it, the calls run")
        }

    @Test
    fun `a command's pause cancelled while it waits for the lock is not kept past allow`() =
        runTest {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val pause = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause(PauseSource.COMMAND) }

            pause.cancel()
            runCurrent()
            assertFalse(rig.tasks.pausePending)
            rig.tasks.allow()
            assertFalse(rig.tasks.pausePending, "allow brings nothing back")
            gate.complete(Unit)
            runCurrent()

            assertFalse(rig.tasks.paused.value)
            answeredNow(opening.await())
            assertEquals(1, first.calls.size)
        }

    @Test
    fun `a new pause still takes effect after allow supersedes an earlier one`() =
        runTest {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val opening = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val older = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }

            rig.tasks.allow()
            val newer = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            assertTrue(rig.tasks.pausePending)

            gate.complete(Unit)
            runCurrent()

            assertTrue(older.isCompleted)
            assertTrue(newer.isCompleted)
            assertTrue(rig.tasks.paused.value)
            assertFalse(rig.tasks.pausePending)
            assertEquals(2L, rig.tasks.pauseRequests)
            assertEquals(texts.paused, answeredNow(opening.await()).text())
            assertTrue(first.calls.isEmpty())
        }

    @Test
    fun `a pause cancelled while it waits for the lock no longer refuses the calls after it`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val pause = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            pause.cancel()
            val after = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_second", 2)) }

            gate.complete(Unit)
            runCurrent()
            val queued = assertInstanceOf(QueuedCall::class.java, after.await(), "queued in the task opened")
            answeredNow(queued)
            assertEquals(1, second.calls.size, "ran")
            assertFalse(rig.tasks.paused.value)
        }

    @Test
    fun `cancelling one of two pauses asked for leaves the other in force`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            val gate = rig.holdingTheFirstOpening()
            val holder = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_first", 1)) }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.submit(call("test_second", 2)) }
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            val remaining = async(start = CoroutineStart.UNDISPATCHED) { rig.tasks.pause() }
            assertEquals(2L, rig.tasks.pauseRequests, "counted as they are asked for")
            assertTrue(rig.tasks.pausePending)

            cancelled.cancel()
            runCurrent()
            assertTrue(rig.tasks.pausePending, "the other one still pending")
            assertEquals(2L, rig.tasks.pauseRequests, "a pause cancelled stays counted")
            gate.complete(Unit)
            runCurrent()

            assertInstanceOf(QueuedCall::class.java, holder.await())
            assertFalse(waiting.await() is QueuedCall, "refused before it is queued in the task")
            assertEquals(texts.paused, answeredNow(waiting.await()).text())
            assertTrue(remaining.isCompleted)
            assertFalse(rig.tasks.pausePending, "none pending once it went through")
            assertTrue(rig.tasks.paused.value)
            assertTrue(second.calls.isEmpty())
        }

    @Test
    fun `the launcher giving no task with no pause asked for is answered busy`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            rig.slotTaken = true
            assertEquals(texts.busy, answeredNow(rig.tasks.submit(call("test_first", 1))).text())
            assertFalse(rig.tasks.paused.value)
        }

    /**
     * A rig whose task's second model request (the driver asked for the call after the first)
     * waits before it reaches the driver until [Parked.go] opens; [Parked.reached] once it waits.
     */
    private class Parked {
        val reached = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()

        fun around(model: ChatModel): ChatModel =
            object : ChatModel by model {
                private var requests = 0

                override suspend fun complete(
                    request: ChatRequest,
                    onDelta: (Delta) -> Unit,
                ): ChatResponse {
                    if (++requests == 2) {
                        reached.complete(Unit)
                        go.await()
                    }
                    return model.complete(request, onDelta)
                }
            }
    }

    /** The first call ran, the second is queued in the task, and the driver is not asked for it yet. */
    private suspend fun TestScope.queuedBehindAParkedRequest(parked: Parked): Pair<ClientRig, ClientCall> {
        val rig = ClientRig(this, listOf(first, second), wrapModel = parked::around)
        rig.tasks.submit(call("test_first", 1))
        runCurrent()
        assertTrue(parked.reached.isCompleted, "the next request waits before the driver")
        assertEquals(1, first.calls.size)
        val queued = assertInstanceOf(QueuedCall::class.java, rig.tasks.submit(call("test_second", 2)))
        assertTrue(second.calls.isEmpty(), "queued, not handed out")
        return rig to queued
    }

    @Test
    fun `a call queued in the task before a pause is asked for does not run once the pause is out`() =
        runTest(timeout = 10.seconds) {
            val parked = Parked()
            val (rig, queued) = queuedBehindAParkedRequest(parked)
            var ranOnceOut: Int? = null
            // As the pause is told (before it answers the queued calls), the driver is asked for the next call.
            val observer =
                launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                    rig.tasks.paused.first { it }
                    parked.go.complete(Unit)
                    runCurrent()
                    ranOnceOut = second.calls.size
                }
            rig.tasks.pause()
            runCurrent()
            observer.join()

            assertEquals(0, ranOnceOut, "not handed out once the pause was asked for")
            assertEquals(texts.paused, answeredNow(queued).text(), "answered paused")
            assertTrue(second.calls.isEmpty(), "never ran")
        }

    @Test
    fun `allow preserves the stop of a pause that already started applying`() =
        runTest {
            val parked = Parked()
            val (rig, queued) = queuedBehindAParkedRequest(parked)
            val observer =
                launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                    rig.tasks.paused.first { it }
                    rig.tasks.allow()
                    assertTrue(rig.tasks.pausePending)
                    parked.go.complete(Unit)
                    runCurrent()
                }

            rig.tasks.pause()
            runCurrent()
            observer.join()

            assertFalse(rig.tasks.paused.value)
            assertFalse(rig.tasks.pausePending)
            assertEquals(texts.paused, answeredNow(queued).text())
            assertTrue(second.calls.isEmpty())
        }

    @Test
    fun `a call queued in the task waits while a pause is pending and runs once it is cancelled`() =
        runTest(timeout = 10.seconds) {
            val parked = Parked()
            val (rig, queued) = queuedBehindAParkedRequest(parked)
            // A pause asked for that waits for the lock: what pause() registers before it.
            val request = rig.tasks.pauses.ask()
            parked.go.complete(Unit)
            runCurrent()
            assertTrue(second.calls.isEmpty(), "not handed out while the pause is pending")
            val answer = async { queued.answer() }
            runCurrent()
            assertFalse(answer.isCompleted, "still queued")

            rig.tasks.pauses.done(request) // cancelled before it had the lock
            runCurrent()
            assertEquals(1, second.calls.size, "handed out once no pause is pending")
            assertInstanceOf(ClientAnswer.Result::class.java, answer.await())
            assertFalse(rig.tasks.paused.value)
        }

    @Test
    fun `a call queued in the task is not handed out at the idle deadline while a pause is pending`() =
        runTest(timeout = 10.seconds) {
            val parked = Parked()
            val (rig, queued) = queuedBehindAParkedRequest(parked)
            val request = rig.tasks.pauses.ask()
            parked.go.complete(Unit)
            runCurrent()
            advanceTimeBy(ClientConfig.DEFAULT_IDLE_MS + 1)
            runCurrent()

            assertEquals(texts.notRun, answeredNow(queued).text(), "the driver closed with it queued")
            assertTrue(second.calls.isEmpty(), "never ran")
            assertEquals(null, rig.tasks.openTask, "the task ended")
            rig.tasks.pauses.done(request)
            runCurrent()
            assertTrue(second.calls.isEmpty(), "not run once the pause is no longer pending either")
        }

    @Test
    fun `a call queued in the task runs as usual with no pause asked for`() =
        runTest(timeout = 10.seconds) {
            val parked = Parked()
            val (_, queued) = queuedBehindAParkedRequest(parked)
            parked.go.complete(Unit)
            runCurrent()

            assertInstanceOf(ClientAnswer.Result::class.java, answeredNow(queued))
            assertEquals(1, second.calls.size)
        }

    @Test
    fun `allowed again once paused, the calls open a task as usual`() =
        runTest(timeout = 10.seconds) {
            val rig = rig()
            rig.tasks.pause()
            assertEquals(texts.paused, answeredNow(rig.tasks.submit(call("test_first", 1))).text())
            rig.tasks.allow()
            val next = rig.tasks.submit(call("test_second", 2))
            answeredNow(next)
            assertEquals(1, rig.launches.size)
            assertEquals(1, second.calls.size)
        }
}
