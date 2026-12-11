package dev.phoneagent.core.session

import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * One writer generation of a session writes its log at a time: [SessionStore.open] takes the log
 * over and fences the stores before it, and is refused ([SessionBusyException], nothing changed)
 * while one of their appends or opens is in flight; a flush is not in flight, but one that returns
 * after the fence fails. Fencing a store fences its own generation, every store of it, and only
 * that one. Bounded: a mutation that leaves a wait hanging fails the test instead of the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SessionStoreOwnershipTest {
    private val storage = InMemoryStoragePort()
    private val files = SessionFiles(storage, StoragePath("sessions/session-1"))
    private val logPath = "sessions/session-1/session.jsonl"
    private var now = 100L
    private val clock = Clock { now++ }

    private suspend fun newStore() =
        SessionStore.create(files, SessionSamples.session, SessionSamples.task, SessionSamples.start, clock)

    private suspend fun seqs(): List<Long> = SessionStore.read(files).records.map { it.seq }

    @Test
    fun `an open while an append of the run before is in flight is refused, and once it ended opens after it`() =
        runTest(timeout = TIMEOUT) {
            val old = newStore()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            storage.beforeAppend = {
                storage.beforeAppend = {}
                entered.complete(Unit)
                release.await()
            }
            val append = async(start = CoroutineStart.UNDISPATCHED) { old.append(TurnStarted(1)) }
            entered.await()
            old.abandon()
            val before = storage.text(logPath)
            assertThrows<SessionBusyException> { SessionStore.open(files, clock) }
            assertEquals(before, storage.text(logPath), "the refused open changed nothing")

            release.complete(Unit)
            assertEquals(2L, append.await().seq, "the append in flight ended")
            val new = SessionStore.open(files, clock).store
            assertEquals(2L, new.lastSeq, "the open read the file as that append left it")
            assertEquals(3L, new.append(TurnEnded(1, TurnEndReason.FAILED)).seq)
            assertEquals(listOf(1L, 2L, 3L), seqs())
        }

    @Test
    fun `an open is taken over at once while the run before only flushes, and that flush then fails`() =
        runTest(timeout = TIMEOUT) {
            val old = newStore()
            old.append(TurnStarted(1))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            storage.beforeSync = {
                storage.beforeSync = {}
                entered.complete(Unit)
                release.await()
            }
            val flush =
                async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        old.flush()
                        null
                    } catch (failed: SessionFlushException) {
                        failed
                    }
                }
            entered.await()
            val new = SessionStore.open(files, clock).store
            release.complete(Unit)
            val failed = flush.await()
            assertTrue(failed?.message.orEmpty().endsWith("taken over by a later run"), "flush: $failed")
            assertEquals(1, storage.syncCount, "the flush under way ended")

            assertThrows<SessionWriteException> { old.append(StepStarted(1, 1)) }
            assertThrows<SessionWriteException> { old.flush() }
            assertEquals(3L, new.append(TurnEnded(1, TurnEndReason.FAILED)).seq)
            new.flush()
            assertEquals(listOf(1L, 2L, 3L), seqs())
        }

    @Test
    fun `fencing a store taken over fences only its own generation`() =
        runTest(timeout = TIMEOUT) {
            val old = newStore()
            val new = SessionStore.open(files, clock).store
            old.abandon()
            assertEquals(2L, new.append(TurnStarted(1)).seq)
            new.flush()
            assertEquals(listOf(1L, 2L), seqs())
        }

    @Test
    fun `a store opened again in a generation is fenced with it`() =
        runTest(timeout = TIMEOUT) {
            val first = newStore()
            val again = SessionStore.reopen(first.writer, files, clock).store
            first.abandon()
            assertThrows<SessionWriteException> { again.append(TurnStarted(1)) }
            assertThrows<SessionWriteException> { SessionStore.reopen(first.writer, files, clock) }
            assertEquals(listOf(1L), seqs())
        }

    @Test
    fun `creating a session whose log exists fences none of its writers`() =
        runTest(timeout = TIMEOUT) {
            val store = newStore()
            assertThrows<SessionWriteException> { newStore() }
            assertEquals(2L, store.append(TurnStarted(1)).seq)
        }

    @Test
    fun `an append the store refuses for a broken rule is no longer in flight`() =
        runTest(timeout = TIMEOUT) {
            val old = newStore()
            assertThrows<IllegalArgumentException> { old.append(TurnEnded(1, TurnEndReason.FAILED)) }
            val new = SessionStore.open(files, clock).store
            assertEquals(2L, new.append(TurnStarted(1)).seq)
        }

    @Test
    fun `closing a closed store does nothing`() =
        runTest(timeout = TIMEOUT) {
            val store = newStore()
            store.close()
            store.close()
            assertEquals(0, storage.openAppenders)
            assertThrows<SessionWriteException> { store.append(TurnStarted(1)) }
        }

    private companion object {
        val TIMEOUT = 10.seconds
    }
}
