@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.SessionWriteException
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A log given up ([LoopLog.abandon]) takes no writes and is not opened again. */
class LoopLogAbandonTest {
    @Test
    fun `a log given up refuses writes and does not open the log again`() =
        runTest {
            val harness = LoopHarness(this)
            val store =
                SessionStore.create(
                    harness.files,
                    LoopHarness.SESSION,
                    LoopHarness.TASK,
                    LoopHarness.ATTENDED,
                    harness.setup.clock,
                )
            val log = LoopLog(harness.setup, store) {}
            val reads = mutableListOf<String>()
            harness.storage.beforeRead = { reads += it }
            log.abandon()

            assertThrows<SessionWriteException> { log.append(TurnStarted(1)) }
            assertFalse(log.reopen(), "not opened again")
            assertEquals(emptyList<String>(), reads, "nothing read to open it")
            assertEquals(1, harness.storage.openAppenders, "the store stays as it was, for the shutdown to close")
            log.close()
            assertEquals(0, harness.storage.openAppenders)
        }
}
