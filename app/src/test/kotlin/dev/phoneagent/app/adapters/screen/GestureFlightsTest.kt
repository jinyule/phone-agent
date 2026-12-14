package dev.phoneagent.app.adapters.screen

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An accessibility gesture counts as in flight on its display from when it is sent until its
 * answer was seen, or its limit passed: a caller that stopped waiting does not end it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, advanceTimeBy
@RunWith(AndroidJUnit4::class)
class GestureFlightsTest {
    private val host = FakeHost()
    private val timings = ScreenTimings()

    /** The limit of a tap gesture: its time and the slack. */
    private val tapLimitMs = timings.tapMs + timings.gestureSlackMs

    /** Taps by gesture on the main display (0), its flight kept in [flights]. */
    private fun TestScope.tapping(flights: GestureFlights) =
        launch {
            host.gestureFlights = flights
            val actuator = Actuator(host, SurfaceRef(0, SurfaceKind.MAIN), GEOMETRY, timings, null) { false }
            actuator.tap(PixelPoint(300f, 925f), press = null, long = false, probe = Still, look = LastLook.NONE)
        }

    @Test
    fun aGestureIsInFlightOnItsDisplayUntilItsAnswerCame() =
        runTest {
            val flights = GestureFlights(StandardTestDispatcher(testScheduler))
            host.gestureAnswerMs = 200
            tapping(flights)
            runCurrent()
            assertEquals("sent", 1, host.gestures.size)
            assertTrue("in flight once sent", flights.isBusy(0))
            assertFalse("on its display only", flights.isBusy(1))
            advanceTimeBy(199)
            assertTrue(flights.isBusy(0))
            advanceTimeBy(2)
            assertFalse("ended with its answer", flights.isBusy(0))
        }

    @Test
    fun aGestureWhoseWaitWasStoppedStaysInFlightUntilItsLimit() =
        runTest {
            val flights = GestureFlights(StandardTestDispatcher(testScheduler))
            host.gestureAnswerMs = 60_000
            val tap = tapping(flights)
            runCurrent()
            advanceTimeBy(100)
            tap.cancel()
            runCurrent()
            assertTrue("its answer was not seen", flights.isBusy(0))
            advanceTimeBy(tapLimitMs - 100 - 1)
            assertTrue("not before its limit", flights.isBusy(0))
            advanceTimeBy(2)
            assertFalse("no longer once its limit passed", flights.isBusy(0))
        }

    @Test
    fun aGestureNotAnsweredInTimeEndsAtItsLimit() =
        runTest {
            val flights = GestureFlights(StandardTestDispatcher(testScheduler))
            host.gestureAnswerMs = 60_000
            tapping(flights)
            runCurrent()
            advanceTimeBy(tapLimitMs - 1)
            assertTrue(flights.isBusy(0))
            advanceTimeBy(2)
            assertFalse(flights.isBusy(0))
        }

    @Test
    fun eachGestureCountsOnceAndTheDisplayIsFreeOnceAllEnded() =
        runTest {
            val flights = GestureFlights(StandardTestDispatcher(testScheduler))
            val first = flights.begin(0, limitMs = 1_000)
            val second = flights.begin(0, limitMs = 5_000)
            first.end()
            first.end()
            assertTrue("the second is still in flight", flights.isBusy(0))
            advanceTimeBy(1_001)
            assertTrue("the first's limit does not end the second", flights.isBusy(0))
            second.end()
            assertFalse(flights.isBusy(0))
        }

    @Test
    fun aHostSendsThroughTheProcesssRecordUnlessItKeepsItsOwn() {
        assertSame(processGestureFlights, DefaultHost(host).gestureFlights)
    }

    /** A host that keeps the interface's record of gestures in flight, as the app's does. */
    private class DefaultHost(
        fake: FakeHost,
    ) : ScreenHost by fake {
        override val gestureFlights: GestureFlights get() = super.gestureFlights
    }

    /** A display that never changes, on a clock that stands still. */
    private object Still : ClickProbe {
        override fun nowMs(): Long = 0

        override suspend fun changed(): Boolean = false
    }
}
