package dev.phoneagent.app.adapters.screen

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog
import kotlin.time.Duration.Companion.seconds

/** How long a cell waits for a read that should be made at once; it fails, not hangs, past it. */
private const val AT_ONCE_MS = 1_000L

/** What a read of the test's own throws: no exception the coroutines library makes or wraps. */
private class ReadFailed(
    message: String,
) : Exception(message)

/**
 * [IsolatedReads] holds one place for a read: taken by the caller before the read is started, given
 * back once the read ended however it ended, cancelled before it ran included; while it is taken
 * the next read waits for it, and that wait ends with its caller. Once closed, a read is made in
 * the caller. A read asked for inside a read fails at once. A wait for a read given up, and that
 * read's end, are logged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class IsolatedReadsTest {
    private val found =
        Capture(GEOMETRY, ScreenReader.read(emptyList(), GEOMETRY, "dev.phoneagent"), null, emptySet(), null, null)

    private fun TestScope.reads(): IsolatedReads = IsolatedReads(StandardTestDispatcher(testScheduler))

    @Test
    fun aReadIsMadeOffTheCallerAndItsResultGivenBack() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            var ran = 0
            val action = async(start = CoroutineStart.UNDISPATCHED) { reads.read { found.also { ran++ } } }

            assertEquals("started, not run yet", 0, ran)
            runCurrent()
            assertEquals(1, ran)
            assertSame(found, action.await())
        }

    @Test
    fun aReadStoppedBeforeItRanGivesItsPlaceBackAndTheNextOneIsMade() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            var ran = 0
            // The action resumes as soon as it is cancelled, before the read it started had its turn.
            val action = launch(UnconfinedTestDispatcher(testScheduler)) { reads.read { found.also { ran++ } } }

            action.cancel()
            runCurrent()

            assertEquals("never ran", 0, ran)
            assertSame(
                "its place is back",
                found,
                withTimeoutOrNull(AT_ONCE_MS) { reads.read { found.also { ran++ } } },
            )
            assertEquals(1, ran)
        }

    @Test
    fun theNextReadWaitsForOneGivenUpToEndAndNoMoreThanOneIsInFlight() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            var inFlight = 0
            var most = 0
            val gate = CompletableDeferred<Unit>()
            val counted: suspend (suspend () -> Unit) -> Capture = { body ->
                most = maxOf(most, ++inFlight)
                try {
                    body()
                } finally {
                    inFlight--
                }
                found
            }
            // A read that goes on after it was given up, as one blocked in a call does.
            val given = launch { reads.read { counted { withContext(NonCancellable) { gate.await() } } } }
            runCurrent()
            given.cancel()
            runCurrent()
            assertTrue("given up at once", given.isCompleted)

            val second = async { reads.read { counted {} } }
            runCurrent()

            assertFalse("not started while the first one runs", second.isCompleted)
            assertEquals(1, most)
            gate.complete(Unit)
            runCurrent()
            assertSame(found, second.await())
            assertEquals(1, most)
        }

    @Test
    fun aWaitForThePlaceEndsWithItsCaller() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            val gate = CompletableDeferred<Unit>()
            val given = launch { reads.read { withContext(NonCancellable) { gate.await() }.let { found } } }
            runCurrent()
            given.cancel()
            var ran = 0
            val waiting = launch { reads.read { found.also { ran++ } } }
            runCurrent()

            waiting.cancel()
            runCurrent()
            gate.complete(Unit)
            runCurrent()

            assertTrue(waiting.isCompleted)
            assertEquals("a wait given up makes no read", 0, ran)
            assertSame("the place is free", found, withTimeoutOrNull(AT_ONCE_MS) { reads.read { found } })
        }

    @Test
    fun onceClosedAReadIsMadeInTheCaller() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            reads.close()
            var ran = 0

            val read = async(start = CoroutineStart.UNDISPATCHED) { reads.read { found.also { ran++ } } }

            assertTrue(reads.closed)
            assertTrue("made at once, in the caller", read.isCompleted)
            assertFalse("not cancelled by the closed scope", read.isCancelled)
            assertEquals(1, ran)
            assertSame(found, read.await())
        }

    @Test
    fun aReadThatThrowsGivesItsPlaceBackAndItsCallerGetsWhatItThrew() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            val thrown = thrownAtOnce { reads.read<Capture> { throw ReadFailed("no window") } }

            assertTrue("what the read threw, not another exception: $thrown", thrown is ReadFailed)
            assertEquals("no window", thrown?.message)
            assertSame("its place is back", found, withTimeoutOrNull(AT_ONCE_MS) { reads.read { found } })
        }

    @Test
    fun aReadMadeInsideAReadFailsAtOnce() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            var ran = 0
            // Not waiting for its own place: it fails, not hangs.
            val thrown = thrownAtOnce { reads.read { reads.read { found.also { ran++ } } } }

            assertEquals("a read of the display is made inside another", thrown?.message)
            assertEquals("never ran", 0, ran)
            assertSame("the place is back", found, withTimeoutOrNull(AT_ONCE_MS) { reads.read { found } })
        }

    @Test
    fun aWaitForAReadGivenUpAndThatReadsEndAreLoggedAndNothingElse() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            assertSame(found, reads.read { found })
            val gate = CompletableDeferred<Unit>()
            val given = launch { reads.read { withContext(NonCancellable) { gate.await() }.let { found } } }
            runCurrent()
            given.cancel()
            runCurrent()
            assertEquals("a read made or given up logs nothing", emptyList<String>(), logs())

            val next = async { reads.read { found } }
            runCurrent()
            assertEquals(listOf("a read waits for a read given up to end"), logs())
            gate.complete(Unit)
            runCurrent()

            assertSame(found, next.await())
            assertEquals(2, logs().size)
            assertTrue(logs()[1], logs()[1].matches(Regex("a read given up ended after \\d+ ms")))
        }

    /**
     * What [block] threw, once the work due now is done (`null` if it returned); it fails if [block]
     * has not ended by then. Run in a scope of its own, so what it throws is not thrown into the test.
     */
    private suspend fun TestScope.thrownAtOnce(block: suspend () -> Any?): Throwable? =
        supervisorScope {
            val running = async { block() }
            runCurrent()
            assertTrue("ended at once", running.isCompleted)
            running.getCompletionExceptionOrNull()
        }

    private fun logs(): List<String> = ShadowLog.getLogsForTag(AndroidScreen.TAG).map { it.msg }
}
