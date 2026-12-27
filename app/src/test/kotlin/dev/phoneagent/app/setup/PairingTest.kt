package dev.phoneagent.app.setup

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adb.PairingOutcome
import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [Pairing] over a fake client, a search over ports a test announces, and a note in memory; on
 * Robolectric for its log.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class PairingTest {
    private val config = SetupConfig(pairingSearchMs = WINDOW_MS, pairingPortWaitMs = WAIT_MS)
    private val announced = MutableSharedFlow<Int>()
    private val code = checkNotNull(PairingInput.code("482913"))

    /** Pairs as [answer] says; records the ports it was asked for. */
    private class FakeClient(
        var answer: suspend () -> PairingOutcome = { PairingOutcome.PAIRED },
    ) : PairingClient {
        val ports = mutableListOf<Int>()
        val codes = mutableListOf<PairingDigits>()

        override suspend fun pair(
            port: Int,
            code: PairingDigits,
        ): PairingOutcome {
            ports += port
            codes += code
            return answer()
        }
    }

    private class MemoryNote(
        var kept: PairingProblem? = null,
    ) : PairingNote {
        var reads = 0

        override fun read(): PairingProblem? {
            reads++
            return kept
        }

        override fun write(problem: PairingProblem?) {
            kept = problem
        }
    }

    private val client = FakeClient()
    private val note = MemoryNote()
    private var launches = 0
    private var ended = 0

    private fun TestScope.pairing(): Pairing {
        lateinit var made: Pairing
        val search =
            PairingSearch(
                { announced.map { PortChange.Announced(it) } },
                backgroundScope,
                config,
                { testScheduler.currentTime },
                ended = {
                    ended++
                    made.searchEnded()
                },
            )
        made = Pairing(client, search, note, paired = { launches++ })
        return made
    }

    /** [pairing] started, with [port] announced. */
    private suspend fun TestScope.searching(port: Int = 40_001): Pairing {
        val pairing = pairing()
        pairing.start()
        runCurrent()
        announced.emit(port)
        runCurrent()
        return pairing
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a code paired at the port found ends the search, forgets the problem and starts the launches`() =
        runTest {
            note.kept = PairingProblem.WRONG_CODE
            val pairing = searching()
            assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
            assertNull(pairing.submit(code, port = null))
            assertEquals(listOf(40_001), client.ports)
            assertEquals(listOf(code), client.codes)
            assertEquals(PairingState.IDLE, pairing.state.value)
            assertNull(note.kept)
            assertEquals(1, launches)
            runCurrent()
            assertEquals(1, ended)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a port the user typed is the one paired with, and the search goes on longer`() =
        runTest {
            val pairing = searching(port = 40_001)
            advanceTimeBy(WINDOW_MS - 1)
            client.answer = { PairingOutcome.WRONG_CODE }
            assertEquals(PairingProblem.WRONG_CODE, pairing.submit(code, port = 37_000))
            assertEquals(listOf(37_000), client.ports)
            advanceTimeBy(WINDOW_MS - 1)
            runCurrent()
            assertEquals(PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE), pairing.state.value)
            assertEquals(0, ended)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `each failure is its problem, kept, and the search goes on`() =
        runTest {
            val rows =
                PairingOutcome.entries.filter { it != PairingOutcome.PAIRED }.map { outcome ->
                    val pairing = searching()
                    client.answer = { outcome }
                    val problem = pairing.submit(code, port = null)
                    Triple(
                        outcome.name,
                        listOf(problem, note.kept, pairing.state.value.problem),
                        List(3) { problemOf(outcome) },
                    )
                }
            assertRows(rows)
            val expected =
                mapOf(
                    PairingOutcome.UNREACHABLE to PairingProblem.UNREACHABLE,
                    PairingOutcome.REJECTED to PairingProblem.REJECTED,
                    PairingOutcome.WRONG_CODE to PairingProblem.WRONG_CODE,
                    PairingOutcome.TIMEOUT to PairingProblem.TIMEOUT,
                    PairingOutcome.TLS to PairingProblem.ERROR,
                    PairingOutcome.PROTOCOL to PairingProblem.ERROR,
                    PairingOutcome.KEY_STORE_FAILED to PairingProblem.KEY_STORE_FAILED,
                )
            assertRows(expected.map { (outcome, problem) -> Triple(outcome.name, problemOf(outcome), problem) })
            assertNull(problemOf(PairingOutcome.PAIRED))
            assertEquals(0, launches)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `no port announced within the wait is no service, and nothing is paired`() =
        runTest {
            val pairing = pairing()
            val problem = async { pairing.submit(code, port = null) }
            advanceTimeBy(WAIT_MS + 1)
            runCurrent()
            assertEquals(PairingProblem.NO_SERVICE, problem.await())
            assertEquals(emptyList<Int>(), client.ports)
            assertEquals(PairingState(PairingStage.SEARCHING, PairingProblem.NO_SERVICE), pairing.state.value)
            assertEquals(PairingProblem.NO_SERVICE, note.kept)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `while a code is paired with the stage says so`() =
        runTest {
            val pairing = searching()
            val answer = CompletableDeferred<PairingOutcome>()
            client.answer = { answer.await() }
            val problem = async { pairing.submit(code, port = null) }
            runCurrent()
            assertEquals(PairingState(PairingStage.PAIRING, null), pairing.state.value)
            answer.complete(PairingOutcome.TIMEOUT)
            assertEquals(PairingProblem.TIMEOUT, problem.await())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a client that throws is an error, and the step does not hang`() =
        runTest {
            val pairing = searching()
            client.answer = { throw IllegalStateException("port 40001 of device emulator-5556") }
            assertEquals(PairingProblem.ERROR, pairing.submit(code, port = null))
            assertEquals(PairingState(PairingStage.SEARCHING, PairingProblem.ERROR), pairing.state.value)
            val logged = ShadowLog.getLogsForTag("PhoneAgentSetup").map { "${it.msg} ${it.throwable}" }
            assertEquals(listOf("pairing failed: java.lang.IllegalStateException null"), logged)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a cancelled pairing goes back to searching and is not a problem`() =
        runTest {
            val pairing = searching()
            client.answer = { CompletableDeferred<PairingOutcome>().await() }
            val problem = async { pairing.submit(code, port = null) }
            runCurrent()
            problem.cancel()
            runCurrent()
            assertTrue(problem.isCancelled)
            assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
            client.answer = { PairingOutcome.PAIRED }
            assertNull("the next one is not held up", pairing.submit(code, port = null))
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a failed notice during cancellation is suppressed by the original cancellation`() =
        runTest {
            assertNoticeSuppressedDuringCancellation(IllegalStateException("the notice failed"))
        }

    @Test(timeout = TIMEOUT_MS)
    fun `an error from the notice during cancellation is suppressed by the original cancellation`() =
        runTest {
            assertNoticeSuppressedDuringCancellation(LinkageError("the notice failed"))
        }

    private suspend fun TestScope.assertNoticeSuppressedDuringCancellation(noticeFailure: Throwable) {
        supervisorScope {
            val pairing = searching()
            client.answer = { awaitCancellation() }
            val cancelled = SubmitCancelled()
            val submit = async { pairing.submit(code, port = null, listener = failingNotice(noticeFailure)) }
            runCurrent()
            assertEquals(PairingStage.PAIRING, pairing.state.value.stage)

            submit.cancel(cancelled)
            runCurrent()

            assertTrue("the submit completed", submit.isCompleted)
            assertSame("the original cancellation reaches the caller", cancelled, submit.getCompletionExceptionOrNull())
            assertEquals(listOf(noticeFailure), cancelled.suppressed.toList())
            assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
            assertNull(note.kept)
        }
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a failed notice during a client error is suppressed by the original error`() =
        runTest {
            supervisorScope {
                val pairing = searching()
                val clientError = LinkageError("the client failed")
                client.answer = { throw clientError }
                val noticeFailure = IllegalStateException("the notice failed")
                val submit = async { pairing.submit(code, port = null, listener = failingNotice(noticeFailure)) }
                runCurrent()

                assertTrue("the submit completed", submit.isCompleted)
                assertSame("the original error reaches the caller", clientError, submit.getCompletionExceptionOrNull())
                assertEquals(listOf<Throwable>(noticeFailure), clientError.suppressed.toList())
                assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
                assertNull(note.kept)
            }
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a notice rethrowing the original error leaves nothing suppressed`() =
        runTest {
            supervisorScope {
                val pairing = searching()
                val clientError = LinkageError("the client failed")
                client.answer = { throw clientError }
                val submit = async { pairing.submit(code, port = null, listener = failingNotice(clientError)) }
                runCurrent()

                assertTrue("the submit completed", submit.isCompleted)
                assertSame("the original error reaches the caller", clientError, submit.getCompletionExceptionOrNull())
                assertTrue(clientError.suppressed.isEmpty())
                assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
            }
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a failed notice for a pairing problem propagates after recording the problem`() =
        runTest {
            supervisorScope {
                val pairing = searching()
                client.answer = { PairingOutcome.WRONG_CODE }
                val noticeFailure = IllegalStateException("the notice failed")
                val submit = async { pairing.submit(code, port = null, listener = failingNotice(noticeFailure)) }
                runCurrent()

                assertTrue("the submit completed", submit.isCompleted)
                assertSame(noticeFailure, submit.getCompletionExceptionOrNull())
                assertEquals(PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE), pairing.state.value)
                assertEquals(PairingProblem.WRONG_CODE, note.kept)
            }
        }

    /** Gives the caller the original cause even with coroutine stack trace recovery enabled. */
    private class SubmitCancelled :
        CancellationException("the submit was cancelled"),
        CopyableThrowable<SubmitCancelled> {
        override fun createCopy(): SubmitCancelled? = null
    }

    private fun failingNotice(failure: Throwable): SubmitListener =
        object : SubmitListener {
            override fun failed(problem: PairingProblem?) = throw failure
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the state starts with the problem kept, read on first use`() =
        runTest {
            note.kept = PairingProblem.REJECTED
            val pairing = pairing()
            assertEquals(0, note.reads)
            assertEquals(PairingState(PairingStage.IDLE, PairingProblem.REJECTED), pairing.state.value)
            assertEquals(1, note.reads)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `going to pair forgets the problem, and coming back extends only a search that runs`() =
        runTest {
            note.kept = PairingProblem.TIMEOUT
            val pairing = pairing()
            pairing.touch()
            runCurrent()
            assertEquals("no search to extend", PairingStage.IDLE, pairing.state.value.stage)
            pairing.start()
            assertNull(note.kept)
            assertEquals(PairingState(PairingStage.SEARCHING, null), pairing.state.value)
            advanceTimeBy(WINDOW_MS - 1)
            pairing.touch()
            advanceTimeBy(WINDOW_MS - 1)
            runCurrent()
            assertEquals(PairingStage.SEARCHING, pairing.state.value.stage)
            advanceTimeBy(2)
            runCurrent()
            assertEquals(PairingStage.IDLE, pairing.state.value.stage)
            assertEquals(1, ended)
            assertFalse(launches > 0)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `pairing again forgets the problem kept, so step 3 says none while it searches`() =
        runTest {
            note.kept = PairingProblem.WRONG_CODE
            val pairing = pairing()
            val step = { SET_UP.copy(pairing = pairing.state.value).step(SetupStep.PAIRING) }
            assertEquals("paired, the problem kept shows nothing", StepView(SetupStep.PAIRING, StepStatus.DONE), step())
            pairing.start()
            assertEquals(StepView(SetupStep.PAIRING, StepStatus.TODO), step())
            assertNull(note.kept)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `forgotten, the search ends, and neither the problem kept nor the ask for the notification stays`() =
        runTest {
            note.kept = PairingProblem.WRONG_CODE
            val idle = pairing()
            assertEquals(PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE), idle.state.value)
            idle.forget()
            assertEquals("with no search", PairingState.IDLE to null, idle.state.value to note.kept)
            val pairing = pairing()
            pairing.withoutNotifications()
            pairing.start()
            runCurrent()
            val before = ended
            pairing.forget()
            assertEquals(PairingState.IDLE, pairing.state.value)
            assertEquals("its notification is taken back", 1, ended - before)
            assertEquals(0, launches)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `forgotten while a code is paired with, that goes on, and leaves the stage idle`() =
        runTest {
            val pairing = searching()
            val answer = CompletableDeferred<PairingOutcome>()
            client.answer = { answer.await() }
            val problem = async { pairing.submit(code, port = null) }
            runCurrent()
            pairing.forget()
            assertEquals(PairingStage.PAIRING, pairing.state.value.stage)
            answer.complete(PairingOutcome.TIMEOUT)
            assertEquals(PairingProblem.TIMEOUT, problem.await())
            assertEquals(PairingState(PairingStage.IDLE, PairingProblem.TIMEOUT), pairing.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `gone to pair without the notification, nothing is searched for and the problem is kept`() =
        runTest {
            note.kept = PairingProblem.TIMEOUT
            val pairing = pairing()
            pairing.withoutNotifications()
            advanceTimeBy(WINDOW_MS + 1)
            runCurrent()
            assertEquals(
                PairingState(PairingStage.IDLE, PairingProblem.TIMEOUT, withoutNotifications = true),
                pairing.state.value,
            )
            assertEquals(PairingProblem.TIMEOUT, note.kept)
            assertEquals("no search ended: none started", 0, ended)
            pairing.notificationsBack()
            assertEquals(PairingState(PairingStage.IDLE, PairingProblem.TIMEOUT), pairing.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the ask to turn the notification on outlasts a search and a try that fails, and goes with one that pairs`() =
        runTest {
            val pairing = pairing()
            pairing.withoutNotifications()
            pairing.start()
            assertEquals(PairingState(PairingStage.SEARCHING, null, withoutNotifications = true), pairing.state.value)
            runCurrent()
            announced.emit(40_001)
            runCurrent()
            client.answer = { PairingOutcome.WRONG_CODE }
            pairing.submit(code, port = null)
            assertEquals(
                PairingState(PairingStage.SEARCHING, PairingProblem.WRONG_CODE, withoutNotifications = true),
                pairing.state.value,
            )
            client.answer = { PairingOutcome.PAIRED }
            assertNull(pairing.submit(code, port = null))
            assertEquals(PairingState.IDLE, pairing.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the ask to turn the notification on outlasts a try under way, one cancelled, and the search's end`() =
        runTest {
            val pairing = pairing()
            pairing.withoutNotifications()
            pairing.start()
            runCurrent()
            announced.emit(40_001)
            runCurrent()
            client.answer = { CompletableDeferred<PairingOutcome>().await() }
            val problem = async { pairing.submit(code, port = null) }
            runCurrent()
            assertEquals(PairingState(PairingStage.PAIRING, null, withoutNotifications = true), pairing.state.value)
            problem.cancel()
            runCurrent()
            assertEquals(PairingState(PairingStage.SEARCHING, null, withoutNotifications = true), pairing.state.value)
            advanceTimeBy(WINDOW_MS + 1)
            runCurrent()
            assertEquals(1, ended)
            assertEquals(PairingState(PairingStage.IDLE, null, withoutNotifications = true), pairing.state.value)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a search that ends as a failed code's stage is written is not shown as under way`() {
        client.answer = { PairingOutcome.WRONG_CODE }
        val ending = endingBetweenReadAndWrite { pairing, _ -> runBlocking { pairing.submit(code, port = 37_000) } }
        assertEquals("one write, the search over", listOf(1, false), listOf(ending.seams, ending.search.searching))
        assertEquals(PairingState(PairingStage.IDLE, PairingProblem.WRONG_CODE), ending.pairing.state.value)
    }

    @Test(timeout = TIMEOUT_MS)
    fun `a search that ends as a cancelled submit's stage is written is not shown as under way`() {
        val entered = CompletableDeferred<Unit>()
        client.answer = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val ending =
            endingBetweenReadAndWrite { pairing, threads ->
                runBlocking {
                    val submitting = threads.launch { pairing.submit(code, port = 37_000) }
                    entered.await()
                    submitting.cancelAndJoin()
                }
            }
        assertEquals("one write, the search over", listOf(1, false), listOf(ending.seams, ending.search.searching))
        assertEquals(PairingState(PairingStage.IDLE, null), ending.pairing.state.value)
    }

    private class Ending(
        val pairing: Pairing,
        val search: PairingSearch,
        val seams: Int,
    )

    /**
     * A pairing on real threads, its search under way; [submit] has it submit, on the calling
     * thread or on those threads' scope, and returns once that is over. As the submit has read the
     * search for its stage and not written it, the search is stopped on another thread, and waited
     * for until it ended or waits for a lock; going to pair, before, writes its stage as usual.
     */
    private fun endingBetweenReadAndWrite(submit: (Pairing, CoroutineScope) -> Unit): Ending {
        val threads = Executors.newFixedThreadPool(2)
        val scope = CoroutineScope(SupervisorJob() + threads.asCoroutineDispatcher())
        try {
            lateinit var made: Pairing
            val search =
                PairingSearch(
                    { flow { awaitCancellation() } },
                    scope,
                    config,
                    { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
                    ended = { made.searchEnded() },
                )
            var seams = 0
            var submitting = false
            val stops = mutableListOf<Thread>()
            made =
                Pairing(client, search, note, paired = {}) {
                    if (!submitting) return@Pairing
                    seams++
                    val stop = thread { search.stop() }
                    stops += stop
                    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
                    while (stop.state != Thread.State.BLOCKED && stop.state != Thread.State.TERMINATED) {
                        check(System.nanoTime() < deadline) { "the stop neither ended nor waited for a lock" }
                        Thread.sleep(1)
                    }
                }
            made.start()
            submitting = true
            submit(made, scope)
            stops.forEach { it.join(TIMEOUT_MS) }
            return Ending(made, search, seams)
        } finally {
            scope.cancel()
            threads.shutdown()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
    }
}
