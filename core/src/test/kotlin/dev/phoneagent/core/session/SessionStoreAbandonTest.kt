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
 * A store given up ([SessionStore.abandon]) lets the write that holds it finish, then writes
 * nothing more: later appends and flushes, and those that were waiting for the store, throw
 * [SessionWriteException] and leave the file as it is; a flush under way ends but fails. Reading
 * and closing work as before. Bounded: a mutation that leaves a wait hanging fails the test
 * instead of the build.
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SessionStoreAbandonTest {
    private val storage = InMemoryStoragePort()
    private val files = SessionFiles(storage, StoragePath("sessions/session-1"))
    private val logPath = "sessions/session-1/session.jsonl"
    private var now = 100L
    private val clock = Clock { now++ }

    private suspend fun newStore() =
        SessionStore.create(files, SessionSamples.session, SessionSamples.task, SessionSamples.start, clock)

    @Test
    fun `a flush under way when the store is given up ends but fails, and nothing is written after it`() =
        runTest(timeout = TIMEOUT) {
            val store = newStore()
            store.append(TurnStarted(1))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            storage.beforeSync = {
                entered.complete(Unit)
                release.await()
            }
            // The failure is caught inside: an async that fails would fail the test's scope.
            val flush =
                async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        store.flush()
                        null
                    } catch (failed: SessionFlushException) {
                        failed
                    }
                }
            entered.await()
            store.abandon()
            storage.beforeSync = {}
            release.complete(Unit)
            val failed = flush.await()
            assertTrue(failed?.message.orEmpty().endsWith("given up"), "the flush reports the fence: $failed")
            assertEquals(1, storage.syncCount, "the flush under way ended")

            val bytes = storage.text(logPath)
            assertThrows<SessionWriteException> { store.append(StepStarted(1, 1)) }
            assertThrows<SessionWriteException> { store.flush() }
            assertEquals(bytes, storage.text(logPath), "nothing was written after it")
            assertEquals(1, storage.syncCount, "no flush after it")
            assertEquals(listOf(SessionSamples.start, TurnStarted(1)), store.records().map { it.event })
            store.close()
            assertEquals(0, storage.openAppenders, "closing still closes the file")
        }

    @Test
    fun `an append waiting for the store when it is given up writes nothing`() =
        runTest(timeout = TIMEOUT) {
            val store = newStore()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            storage.beforeAppend = {
                entered.complete(Unit)
                release.await()
            }
            val holder = async(start = CoroutineStart.UNDISPATCHED) { store.append(TurnStarted(1)) }
            entered.await()
            storage.beforeAppend = {}
            // The refusal is caught inside: an async that fails would fail the test's scope.
            val waiter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        store.append(StepStarted(1, 1))
                        null
                    } catch (refused: SessionWriteException) {
                        refused
                    }
                }
            store.abandon()
            release.complete(Unit)
            assertEquals(TurnStarted(1), holder.await().event, "the append under way was written")
            val refused = waiter.await()
            assertTrue(refused?.message.orEmpty().endsWith("given up"), "refused: $refused")
            assertEquals(listOf(SessionSamples.start, TurnStarted(1)), store.records().map { it.event })
            assertTrue("step/start" !in storage.text(logPath), "the waiting append was not written")
        }

    private companion object {
        val TIMEOUT = 10.seconds
    }
}
