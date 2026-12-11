package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.PortChange
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PairingSearch] in virtual time, over ports a test announces. */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingSearchTest {
    private val config = SetupConfig(pairingSearchMs = WINDOW_MS, pairingPortWaitMs = WAIT_MS)
    private val announced = MutableSharedFlow<PortChange>()
    private var collecting = 0
    private var collections = 0
    private var ended = 0

    /** The search's end after each extension, as it tells it. */
    private val ends = mutableListOf<Long>()

    private fun TestScope.search(
        ports: () -> Flow<PortChange> = {
            announced
                .onStart {
                    collecting++
                    collections++
                }.onCompletion { collecting-- }
        },
        scope: CoroutineScope = backgroundScope,
    ): PairingSearch =
        PairingSearch(
            ports = ports,
            scope = scope,
            config = config,
            now = { testScheduler.currentTime },
            extended = { ends += it },
            ended = { ended++ },
        )

    private suspend fun announce(port: Int) = announced.emit(PortChange.Announced(port))

    private suspend fun withdraw(port: Int) = announced.emit(PortChange.Withdrawn(port))

    @Test(timeout = TIMEOUT_MS)
    fun `the search runs until the window after the last extension, then ends once`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            assertTrue(search.searching)
            assertEquals(1, collecting)
            advanceTimeBy(WINDOW_MS / 2)
            search.extend()
            advanceTimeBy(WINDOW_MS / 2 + 1)
            assertTrue("an extension moves the end", search.searching)
            assertEquals(0, ended)
            advanceTimeBy(WINDOW_MS / 2)
            runCurrent()
            assertFalse(search.searching)
            assertEquals(1, ended)
            assertEquals(0, collecting)
            assertEquals(1, collections)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `each extension tells where the search ends now, also one that starts it`() =
        runTest {
            val search = search()
            search.extend()
            advanceTimeBy(WINDOW_MS / 2)
            val code = async { search.port() }
            runCurrent()
            code.cancel()
            advanceTimeBy(WINDOW_MS + 1)
            runCurrent()
            assertFalse(search.searching)
            search.extend()
            assertEquals(listOf(WINDOW_MS, WINDOW_MS / 2 + WINDOW_MS, WINDOW_MS / 2 + 2 * WINDOW_MS + 1), ends)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the port announced last is the one to pair with`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            announce(40_001)
            announce(40_002)
            assertEquals(40_002, search.port())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code with no port yet starts the search and waits the configured time for one`() =
        runTest {
            val search = search()
            val port = async { search.port() }
            runCurrent()
            assertTrue(search.searching)
            advanceTimeBy(WAIT_MS - 1)
            runCurrent()
            assertFalse(port.isCompleted)
            announce(40_003)
            runCurrent()
            assertTrue(port.isCompleted)
            assertEquals(40_003, port.await())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `no port within the wait is none`() =
        runTest {
            val search = search()
            val port = async { search.port() }
            advanceTimeBy(WAIT_MS + 1)
            runCurrent()
            assertTrue(port.isCompleted)
            assertNull(port.await())
            assertTrue("the search goes on for the window", search.searching)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a code extends the search`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            announce(40_004)
            advanceTimeBy(WINDOW_MS - 1)
            assertEquals(40_004, search.port())
            advanceTimeBy(WINDOW_MS - 1)
            runCurrent()
            assertTrue(search.searching)
            assertEquals(0, ended)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the port of a search that ended does not count for the next`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            announce(40_005)
            advanceTimeBy(WINDOW_MS + 1)
            runCurrent()
            assertFalse(search.searching)
            val port = async { search.port() }
            advanceTimeBy(WAIT_MS + 1)
            runCurrent()
            assertNull(port.await())
            assertEquals(2, collections)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `stopping ends the search at once and forgets its port`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            announce(40_006)
            search.stop()
            runCurrent()
            assertFalse(search.searching)
            assertEquals(1, ended)
            assertEquals(0, collecting)
            search.stop()
            assertEquals("stopping twice ends once", 1, ended)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `a port withdrawn is not the one to pair with, another withdrawn leaves it`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            announce(40_010)
            announce(40_011)
            withdraw(40_010)
            assertEquals(40_011, search.port())
            withdraw(40_011)
            val port = async { search.port() }
            runCurrent()
            assertFalse("no port is left", port.isCompleted)
            announce(40_012)
            assertEquals(40_012, port.await())
            assertTrue(search.searching)
        }

    @Test(timeout = TIMEOUT_MS)
    fun `discovery that fails ends the search, and the next action searches anew`() =
        runTest {
            val failures = mutableListOf<String?>()
            var tries = 0
            val search =
                search(
                    ports = {
                        flow {
                            check(++tries > 1) { "discovery failed" }
                            emit(PortChange.Announced(40_007))
                            awaitCancellation()
                        }
                    },
                    // As the setup's scope: a search that fails is logged there, nothing else.
                    scope =
                        CoroutineScope(
                            backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job) +
                                CoroutineExceptionHandler { _, failed -> failures += failed.message },
                        ),
                )
            search.extend()
            runCurrent()
            assertEquals(Triple(false, 1, listOf("discovery failed")), Triple(search.searching, ended, failures))
            assertEquals(40_007, search.port())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `discovery that ends by itself ends the search at once, and the next action searches anew`() =
        runTest {
            var tries = 0
            val search =
                search(
                    ports = {
                        flow {
                            // The first ends at once, as when the system cannot start discovery.
                            if (++tries == 1) return@flow
                            emit(PortChange.Announced(40_008))
                            awaitCancellation()
                        }
                    },
                )
            search.extend()
            runCurrent()
            assertEquals(false to 1, search.searching to ended)
            assertEquals(40_008, search.port())
        }

    @Test(timeout = TIMEOUT_MS)
    fun `the discovery of a stopped search that ends after the next extend leaves the new search running`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            search.stop()
            // A new search, before the stopped one's discovery has ended.
            search.extend()
            val before = listOf(search.searching, ended)
            runCurrent()
            assertEquals(listOf(listOf(true, 1), true, 1, 1), listOf(before, search.searching, ended, collecting))
        }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
    }
}
