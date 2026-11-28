@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.screen

import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.Strokes
import dev.phoneagent.core.ports.SystemKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HelperInputTest {
    private val helper = FakeHelperCore()
    private val input = HelperInput(helper)

    @Test
    fun aPressInPlaceIsADownAndAnUpAtOnePixel() {
        val (xs, ys, times) = HelperInput.pointsOf(Stroke(listOf(PixelPoint(300.4f, 925.6f)), 0, 100))

        assertArrayEquals(intArrayOf(300, 300), xs)
        assertArrayEquals(intArrayOf(926, 926), ys)
        assertArrayEquals(longArrayOf(0, 100), times)
    }

    @Test
    fun aSwipeMovesAFrameAtATimeFromItsStartToItsEnd() {
        val (xs, ys, times) =
            HelperInput.pointsOf(Stroke(listOf(PixelPoint(500f, 1500f), PixelPoint(500f, 500f)), 0, 160))

        assertEquals(11, times.size)
        assertArrayEquals(LongArray(11) { it * 16L }, times)
        assertArrayEquals(IntArray(11) { 500 }, xs)
        assertArrayEquals(IntArray(11) { 1500 - it * 100 }, ys)
    }

    @Test
    fun aPathPassesThroughEachOfItsPointsAndAShortOneStillHasOneStepPerSegment() {
        val path = listOf(PixelPoint(0f, 0f), PixelPoint(100f, 0f), PixelPoint(100f, 100f))

        val (xs, ys, times) = HelperInput.pointsOf(Stroke(path, 0, 10))

        assertArrayEquals(intArrayOf(0, 100, 100), xs)
        assertArrayEquals(intArrayOf(0, 0, 100), ys)
        assertArrayEquals(longArrayOf(0, 5, 10), times)
    }

    @Test
    fun aLongStrokeIsCutToTheHelpersLimit() {
        val (xs, _, times) = HelperInput.pointsOf(Stroke(listOf(PixelPoint(0f, 0f), PixelPoint(999f, 0f)), 0, 60_000))

        assertEquals(Strokes.MAX_POINTS, xs.size)
        assertEquals(0L, times.first())
        assertEquals(60_000L, times.last())
        assertEquals(999, xs.last())
        assertTrue((1 until times.size).all { times[it] >= times[it - 1] })
    }

    @Test
    fun aStrokeGoesToTheDisplayAfterItsStart() =
        runTest {
            assertTrue(input.stroke(11, Stroke(listOf(PixelPoint(1f, 2f)), startMs = 250, durationMs = 50)))

            assertEquals(250, currentTime)
            assertEquals(listOf("injectStroke 11"), helper.calls)
            assertArrayEquals(longArrayOf(0, 50), helper.strokes.single().third)
        }

    @Test
    fun onlyBackIsInjectedAsAKey() =
        runTest {
            assertTrue(input.key(11, SystemKey.BACK))
            assertFalse(input.key(11, SystemKey.HOME))
            assertFalse(input.key(11, SystemKey.ENTER))

            assertEquals(listOf(11 to KeyEvent.KEYCODE_BACK), helper.keys)
        }

    @Test
    fun aRefusedOrUnansweredCallIsNotInjected() =
        runTest {
            helper.strokeAnswer = false
            assertFalse(input.stroke(11, Stroke(listOf(PixelPoint(1f, 2f)), 0, 50)))

            helper.fail = "gone"
            assertFalse(input.stroke(11, Stroke(listOf(PixelPoint(1f, 2f)), 0, 50)))
            assertFalse(input.key(11, SystemKey.BACK))
        }
}
