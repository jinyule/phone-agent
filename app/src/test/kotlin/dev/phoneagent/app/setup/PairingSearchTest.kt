package dev.phoneagent.app.setup

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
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
    private val announced = MutableSharedFlow<Int>()
    private var collecting = 0
    private var collections = 0
    private var ended = 0

    private fun TestScope.search(): PairingSearch =
        PairingSearch(
            ports = {
                announced
                    .onStart {
                        collecting++
                        collections++
                    }.onCompletion { collecting-- }
            },
            scope = backgroundScope,
            config = config,
            now = { testScheduler.currentTime },
            ended = { ended++ },
        )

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
    fun `the port announced last is the one to pair with`() =
        runTest {
            val search = search()
            search.extend()
            runCurrent()
            announced.emit(40_001)
            announced.emit(40_002)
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
            announced.emit(40_003)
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
            announced.emit(40_004)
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
            announced.emit(40_005)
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
            announced.emit(40_006)
            search.stop()
            runCurrent()
            assertFalse(search.searching)
            assertEquals(1, ended)
            assertEquals(0, collecting)
            search.stop()
            assertEquals("stopping twice ends once", 1, ended)
        }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        const val WINDOW_MS = 600_000L
        const val WAIT_MS = 5_000L
    }
}
