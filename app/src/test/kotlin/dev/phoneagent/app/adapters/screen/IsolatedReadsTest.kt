package dev.phoneagent.app.adapters.screen

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

private const val RUNNING = "an abandoned read is still running"

/**
 * [IsolatedReads] holds one place for a read: taken by the caller before the read is started, given
 * back once the read ended however it ended, cancelled before it ran included; while it is taken
 * no other read is started.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class IsolatedReadsTest {
    private val found =
        Capture(GEOMETRY, ScreenReader.read(emptyList(), GEOMETRY, "dev.phoneagent"), null, emptySet(), null, null)

    private fun TestScope.reads(): IsolatedReads = IsolatedReads(StandardTestDispatcher(testScheduler))

    @Test
    fun aReadsPlaceIsTakenBeforeTheReadRuns() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            var ran = 0
            val action = launch(start = CoroutineStart.UNDISPATCHED) { reads.captured { found.also { ran++ } } }

            assertEquals("started, not run yet", 0, ran)
            assertEquals(RUNNING, reads.unavailable)
            runCurrent()
            assertEquals(1, ran)
            assertNull("its place is back once it ended", reads.unavailable)
            assertEquals(true, action.isCompleted)
        }

    @Test
    fun aReadStoppedBeforeItRanGivesItsPlaceBackAndTheNextOneIsMade() =
        runTest(timeout = 10.seconds) {
            val reads = reads()
            var ran = 0
            // The action resumes as soon as it is cancelled, before the read it started had its turn.
            val action = launch(UnconfinedTestDispatcher(testScheduler)) { reads.captured { found.also { ran++ } } }
            assertEquals(RUNNING, reads.unavailable)

            action.cancel()
            runCurrent()

            assertEquals("never ran", 0, ran)
            assertNull("its place is back", reads.unavailable)
            assertSame(found, reads.captured { found.also { ran++ } })
            assertEquals(1, ran)
        }

    @Test
    fun noMoreThanOneReadIsInFlightAtATime() =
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
            val given = launch { reads.captured { counted { withContext(NonCancellable) { gate.await() } } } }
            runCurrent()
            given.cancel()
            runCurrent()

            val second = reads.captured { counted {} }

            assertNull("not started while the first one runs", second)
            assertEquals(1, most)
            gate.complete(Unit)
            runCurrent()
            assertNull(reads.unavailable)
            assertSame(found, reads.captured { counted {} })
            assertEquals(1, most)
        }
}
