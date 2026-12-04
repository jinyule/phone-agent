@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.SessionWriteException
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskLevelChanged
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.storage.FileStoragePort
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * On real files ([FileStoragePort] on a temp dir, its I/O on the test's scheduler): a write of an
 * earlier run that is still in flight keeps a later run from opening the log, and once it lands the
 * later run opens the file as it left it, so no earlier write replaces or duplicates what the later
 * run wrote. The earlier writes held here: the rewrite that drops a torn last line, a reopen past
 * its read of the log, an append past the store's checks. Bounded: every hold is released in a
 * finally.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SessionOwnershipFileTest {
    @TempDir
    lateinit var dir: Path

    /**
     * [real] whose next append of a record containing [tearOf] writes half of it and fails, and
     * whose next calls are held as the test arms them.
     */
    private class Trapped(
        private val real: StoragePort,
    ) : StoragePort by real {
        var tearOf: String? = null
        var holdRewrite: CompletableDeferred<Unit>? = null
        var holdRead: CompletableDeferred<Unit>? = null
        var holdAppend: CompletableDeferred<Unit>? = null
        val held = CompletableDeferred<Unit>()

        override suspend fun read(path: StoragePath): ByteArray? {
            val snapshot = real.read(path)
            holdRead?.let { hold ->
                holdRead = null
                held.complete(Unit)
                hold.await()
            }
            return snapshot
        }

        override suspend fun writeAtomically(
            path: StoragePath,
            bytes: ByteArray,
        ) {
            holdRewrite?.let { hold ->
                holdRewrite = null
                held.complete(Unit)
                hold.await()
            }
            real.writeAtomically(path, bytes)
        }

        override suspend fun openAppender(path: StoragePath): StorageAppender {
            val inner = real.openAppender(path)
            return object : StorageAppender by inner {
                override suspend fun append(bytes: ByteArray) {
                    holdAppend?.let { hold ->
                        holdAppend = null
                        held.complete(Unit)
                        hold.await()
                    }
                    val tear = tearOf
                    if (tear != null && tear in bytes.decodeToString()) {
                        tearOf = null
                        inner.append(bytes.copyOf(bytes.size / 2))
                        throw IOException("torn write")
                    }
                    inner.append(bytes)
                }
            }
        }
    }

    private fun TestScope.port(): Trapped = Trapped(FileStoragePort(dir, StandardTestDispatcher(testScheduler)))

    private fun logBytes(): ByteArray = Files.readAllBytes(dir.resolve("sessions/s1/session.jsonl"))

    @Test
    fun `a held repair rewrite keeps the next run out until it lands, and the next run's records stay`() =
        runTest(timeout = TIMEOUT) {
            val port = port()
            val model = FakeChatModel().answers("一").answers("二")
            val harness = LoopHarness(this, model)
            val files = SessionFiles(port, StoragePath("sessions/s1"))
            // Every request is checked against the log on the real files (phase1 §3.9 rule 1).
            val plan = harness.setup.plan.copy(model = ReplayChecker(files, strict = true).wrap(model))
            val setup = harness.setup.copy(files = files, plan = plan)
            val old = AgentLoop.start(setup, SESSION, harness.settings, harness.loopScope)
            advanceUntilIdle()
            val hold = CompletableDeferred<Unit>()
            try {
                port.tearOf = "\"type\":\"turn/start\""
                port.holdRewrite = hold
                old.followup(text("go"))
                port.held.await()
                advanceTimeBy(LoopConfig.DEFAULT_STOP_DEADLINE_MS)
                runCurrent()
                assertEquals(Phase.Stopped(StopCause.ERROR), old.phase.value)
                val atDeadline = logBytes()

                assertThrows<SessionBusyException> { AgentLoop.resume(setup, harness.loopScope, afterStop = true) }
                assertTrue(atDeadline.contentEquals(logBytes()), "the refused resume changed nothing")

                hold.complete(Unit)
                advanceUntilIdle()
                val next = AgentLoop.resume(setup, harness.loopScope, afterStop = true)
                val published = mutableListOf<Long>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    next.events.collect { if (it is LoopEvent.Recorded) published += it.record.seq }
                }
                next.followup(text("继续"))
                advanceUntilIdle()
                next.followup(text("再来"))
                advanceUntilIdle()
                assertEquals(Phase.Done, next.phase.value)

                val records = SessionStore.read(setup.files).records
                assertEquals(1, records.count { it.event is SessionResumed })
                val said = records.mapNotNull { (it.event as? UserMessage)?.parts }
                assertEquals(listOf(text("继续").parts, text("再来").parts), said, "the next run's commands")
                val inFile = records.map { it.seq }.filter { it in published }
                assertEquals(published, inFile, "every seq the next run published is in the file, in order")
                assertTrue(published.isNotEmpty())
            } finally {
                hold.complete(Unit)
                advanceUntilIdle()
            }
            assertEquals(emptyList<Throwable>(), harness.uncaught)
        }

    @Test
    fun `a reopen held after reading the log keeps a new open out, and lands before it`() =
        runTest(timeout = TIMEOUT) {
            val port = port()
            val harness = LoopHarness(this)
            val files = SessionFiles(port, StoragePath("sessions/s1"))
            val old = SessionStore.create(files, SESSION, TASK, harness.settings, harness.setup.clock)
            val log = LoopLog(harness.setup.copy(files = files), old) {}
            port.tearOf = "\"type\":\"task/level-changed\""
            assertThrows<SessionWriteException> { log.append(TaskLevelChanged(SecurityLevel.STANDARD)) }
            val hold = CompletableDeferred<Unit>()
            port.holdRead = hold
            val reopen = async { log.reopen() }
            try {
                runCurrent()
                port.held.await()
                log.abandon()
                assertThrows<SessionBusyException> { SessionStore.open(files, harness.setup.clock) }

                hold.complete(Unit)
                runCurrent()
                assertFalse(reopen.await(), "the reopen of the fenced log is not used")
                assertEquals(1L, SessionStore.read(files).lastSeq, "its repair dropped the torn line")
                val new = SessionStore.open(files, harness.setup.clock).store
                new.append(SessionResumed(0))
                new.append(TaskStopped(StopCause.USER))
                new.flush()
                new.close()
                assertEquals(listOf(1L, 2L, 3L), SessionStore.read(files).records.map { it.seq })
            } finally {
                hold.complete(Unit)
                runCurrent()
                reopen.join()
                log.close()
            }
        }

    @Test
    fun `an append held past the store's checks keeps a new open out, and the new run appends after it`() =
        runTest(timeout = TIMEOUT) {
            val port = port()
            val harness = LoopHarness(this)
            val files = SessionFiles(port, StoragePath("sessions/s1"))
            val old = SessionStore.create(files, SESSION, TASK, harness.settings, harness.setup.clock)
            val hold = CompletableDeferred<Unit>()
            port.holdAppend = hold
            val append = async { old.append(TaskLevelChanged(SecurityLevel.STANDARD)) }
            try {
                runCurrent()
                port.held.await()
                old.abandon()
                assertThrows<SessionBusyException> { SessionStore.open(files, harness.setup.clock) }

                hold.complete(Unit)
                runCurrent()
                assertEquals(2L, append.await().seq)
                val new = SessionStore.open(files, harness.setup.clock).store
                assertEquals(3L, new.append(SessionResumed(0)).seq)
                new.flush()
                new.close()
                assertEquals(listOf(1L, 2L, 3L), SessionStore.read(files).records.map { it.seq })
            } finally {
                hold.complete(Unit)
                runCurrent()
                append.join()
                old.close()
            }
        }

    private companion object {
        val SESSION = LoopHarness.SESSION
        val TASK = LoopHarness.TASK
        val TIMEOUT = 30.seconds
    }
}
