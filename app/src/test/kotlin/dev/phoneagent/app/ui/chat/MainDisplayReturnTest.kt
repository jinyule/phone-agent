package dev.phoneagent.app.ui.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app gives the main display back: it leaves, then waits until another app's window stayed on
 * top for the quiet time, at most the limit; it does not wait when it did not leave.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy
class MainDisplayReturnTest {
    private val timings = ReturnTimings(limitMs = 2_000, quietMs = 300, pollMs = 50)

    /** What the main display shows on top; each read is counted. */
    private var shown: MainFront? = OWN
    private var reads = 0

    private fun TestScope.returns(): MainDisplayReturn =
        MainDisplayReturn(OWN_PACKAGE, timings, StandardTestDispatcher(testScheduler)) {
            reads++
            shown
        }

    @Test
    fun itLeavesFirstThenWaitsUntilAnotherAppsWindowStayedOnTopForTheQuietTime() =
        runTest {
            var readsWhenLeft = -1
            val waited = async { returns().leave { true.also { readsWhenLeft = reads } } }
            runCurrent()
            assertEquals("left before the display was read", 0, readsWhenLeft)
            advanceTimeBy(500)
            shown = OTHER
            advanceTimeBy(250)
            assertFalse("settled before the quiet time passed", waited.isCompleted)
            advanceTimeBy(100)
            assertTrue("settled once the quiet time passed", waited.isCompleted)
            assertTrue(waited.await())
        }

    @Test
    fun anotherWindowOnTopStartsTheQuietTimeAnew() =
        runTest {
            shown = OTHER
            val waited = async { returns().leave { true } }
            advanceTimeBy(200)
            shown = OTHER.copy(window = 8)
            advanceTimeBy(250)
            assertFalse("the new window's quiet time had not passed", waited.isCompleted)
            advanceTimeBy(100)
            assertTrue(waited.isCompleted)
        }

    @Test
    fun withThisAppStillOnTopItGivesUpAtTheLimit() =
        runTest {
            val waited = async { returns().leave { true } }
            advanceTimeBy(1_999)
            assertFalse(waited.isCompleted)
            advanceTimeBy(2)
            assertTrue(waited.isCompleted)
            assertFalse(waited.await())
        }

    @Test
    fun withNothingReadableOnTopItGivesUpAtTheLimit() =
        runTest {
            shown = null
            val waited = async { returns().leave { true } }
            advanceTimeBy(1_999)
            assertFalse(waited.isCompleted)
            advanceTimeBy(2)
            assertFalse(waited.await())
        }

    @Test
    fun withNoQuietTimeTheFirstReadOfAnotherAppIsEnough() =
        runTest {
            shown = OTHER
            val returns =
                MainDisplayReturn(
                    OWN_PACKAGE,
                    timings.copy(quietMs = 0),
                    StandardTestDispatcher(testScheduler),
                ) { OTHER }
            val waited = async { returns.leave { true } }
            runCurrent()
            assertTrue(waited.isCompleted)
            assertTrue(waited.await())
        }

    @Test
    fun anAppThatDidNotLeaveDoesNotWait() =
        runTest {
            val waited = async { returns().leave { false } }
            runCurrent()
            assertTrue(waited.isCompleted)
            assertFalse(waited.await())
            assertEquals(0, reads)
        }

    @Test
    fun thisAppBackOnTopInBetweenStartsTheQuietTimeAnew() =
        runTest {
            shown = OTHER
            var ended = -1L
            backgroundScope.launch {
                returns().leave { true }
                ended = testScheduler.currentTime
            }
            // Another app read at 0, 50, 100 and 150; this app at 200; the other one again from 250.
            advanceTimeBy(175)
            shown = OWN
            advanceTimeBy(50)
            shown = OTHER
            advanceTimeBy(2_000)
            assertEquals("quiet from the read at 250 on", 550L, ended)
        }

    @Test
    fun nothingReadableOnTopInBetweenStartsTheQuietTimeAnew() =
        runTest {
            shown = OTHER
            var ended = -1L
            backgroundScope.launch {
                returns().leave { true }
                ended = testScheduler.currentTime
            }
            advanceTimeBy(175)
            shown = null
            advanceTimeBy(50)
            shown = OTHER
            advanceTimeBy(2_000)
            assertEquals("quiet from the read at 250 on", 550L, ended)
        }

    @Test
    fun withNoQuietTimeThisAppOnTopStillDoesNotCount() =
        runTest {
            val returns =
                MainDisplayReturn(OWN_PACKAGE, timings.copy(quietMs = 0), StandardTestDispatcher(testScheduler)) { OWN }
            val waited = async { returns.leave { true } }
            advanceTimeBy(1_999)
            assertFalse("not settled while this app is on top", waited.isCompleted)
            advanceTimeBy(2)
            assertFalse(waited.await())
        }

    @Test
    fun theDefaultTimingsAreTheDocumentedOnes() {
        assertEquals(ReturnTimings(limitMs = 2_000, quietMs = 300, pollMs = 50), ReturnTimings())
    }

    @Test
    fun theReturnOfAScopeIsOneForAllItsWaitsAndIsClosedWithIt() {
        val scope = CoroutineScope(Job())
        val returns = mainDisplayReturnIn(scope, OWN_PACKAGE)
        assertSame(returns, mainDisplayReturnIn(scope, OWN_PACKAGE))
        assertFalse(returns.closed)
        val other = CoroutineScope(Job())
        assertNotSame("another scope has its own", returns, mainDisplayReturnIn(other, OWN_PACKAGE))
        scope.cancel()
        assertTrue("closed once its scope ended", returns.closed)
        other.cancel()
    }

    @Test
    fun theTimingsAreCheckedAsTheyAreBuilt() {
        ReturnTimings(limitMs = 1, quietMs = 0, pollMs = 1)
        ReturnTimings(limitMs = 10_000, quietMs = 10_000, pollMs = 10_000)
        // Each is refused by the check of the field it gets wrong, not by another one.
        val refusedBy =
            listOf(
                { ReturnTimings(limitMs = 0, quietMs = 0, pollMs = 1) },
                { ReturnTimings(limitMs = 10_001) },
                { ReturnTimings(limitMs = 100, quietMs = 101) },
                { ReturnTimings(quietMs = -1) },
                { ReturnTimings(limitMs = 100, quietMs = 0, pollMs = 101) },
                { ReturnTimings(pollMs = 0) },
            ).map { build ->
                assertThrows(IllegalArgumentException::class.java) { build() }.message?.substringBefore(" ")
            }
        assertEquals(listOf("limitMs", "limitMs", "quietMs", "quietMs", "pollMs", "pollMs"), refusedBy)
    }

    private companion object {
        const val OWN_PACKAGE = "dev.phoneagent"
        val OWN = MainFront(window = 3, pkg = OWN_PACKAGE)
        val OTHER = MainFront(window = 7, pkg = "com.example.notes")
    }
}
