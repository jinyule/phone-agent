@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.IOException

/** [HostIds]: generated once and saved, never replaced. */
class HostIdsTest {
    /** A store in memory; [gate] holds the first read until it completes. */
    private class FakeStore(
        var saved: String? = null,
    ) : HostIdStore {
        var readFailure: IOException? = null
        var writeFailures = 0
        var reads = 0
        val writes = mutableListOf<String>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun read(): String? {
            reads += 1
            gate?.also { gate = null }?.await()
            readFailure?.let { throw it }
            return saved
        }

        override suspend fun write(value: String) {
            writes += value
            if (writeFailures > 0) {
                writeFailures -= 1
                throw IOException("test: write refused")
            }
            saved = value
        }
    }

    private val zeros = "urn:uuid:00000000-0000-4000-8000-000000000000"

    private fun random(vararg fills: Int) = ScriptedRandom(fills.map { fill -> ByteArray(16) { fill.toByte() } })

    @Test
    fun `none saved - one is generated, saved and kept`() =
        runTest {
            val store = FakeStore()
            val ids = HostIds(store, random(0))
            assertEquals(zeros, ids.current()?.value)
            assertEquals(zeros, ids.current()?.value)
            assertEquals(listOf(zeros), store.writes)
        }

    @Test
    fun `a saved id is used as it is`() =
        runTest {
            val saved = "urn:uuid:12345678-1234-4234-8234-123456789abc"
            val store = FakeStore(saved)
            assertEquals(saved, HostIds(store, random()).current()?.value)
            assertEquals(emptyList<String>(), store.writes)
        }

    @Test
    fun `an id that cannot be read, or is not a host id, is never replaced`() =
        runTest {
            val unreadable =
                FakeStore("urn:uuid:12345678-1234-4234-8234-123456789abc").apply {
                    readFailure =
                        IOException("test: locked")
                }
            assertNull(HostIds(unreadable, random()).current())
            val malformed = FakeStore("not a host id")
            assertNull(HostIds(malformed, random()).current())
            assertEquals(emptyList<String>(), unreadable.writes + malformed.writes)
            assertEquals("not a host id", malformed.saved)
        }

    @Test
    fun `an id that cannot be saved is not used, and the next call makes another`() =
        runTest {
            val store = FakeStore().apply { writeFailures = 1 }
            val ids = HostIds(store, random(0, -1))
            assertNull(ids.current())
            assertEquals("urn:uuid:ffffffff-ffff-4fff-bfff-ffffffffffff", ids.current()?.value)
            assertEquals(2, store.writes.size)
        }

    @Test
    fun `two callers at once get one id, saved once`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val store = FakeStore().apply { this.gate = gate }
            val ids = HostIds(store, random(0, -1))
            val first = async { ids.current() }
            val second = async { ids.current() }
            testScheduler.advanceUntilIdle()
            assertEquals(1, store.reads, "the second caller waits for the first")
            gate.complete(Unit)
            assertEquals(listOf(zeros, zeros), listOf(first.await()?.value, second.await()?.value))
            assertEquals(listOf(zeros), store.writes)
        }
}
