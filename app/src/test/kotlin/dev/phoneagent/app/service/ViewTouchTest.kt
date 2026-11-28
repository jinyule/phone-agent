package dev.phoneagent.app.service

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.TouchSurface
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** How a display takes touches from what its views read, and what is taken where the system gives nothing. */
@RunWith(AndroidJUnit4::class)
class ViewTouchTest {
    @Test
    fun whatTheSystemGivesIsTaken() {
        assertEquals(TouchSurface(1080, 2400, 0, 400), touchSurfaceOf(3, 1080, 2400, ViewTouch(0, 400), 420))
        assertEquals(TouchSurface(1080, 2400, 21, 1), touchSurfaceOf(3, 1080, 2400, ViewTouch(21, 1), 420))
    }

    @Test
    fun aSlopNotGivenIs8DpAtTheDensityRoundedAsAndroidRoundsIt() {
        val slops = listOf(420, 470, 480, 540).map { touchSurfaceOf(3, 1080, 2400, ViewTouch(-1, 400), it).touchSlopPx }

        assertEquals(listOf(21, 24, 24, 27), slops)
    }

    @Test
    fun withoutADensityTheSlopIs8DpAtTheHighestCommonOne() {
        val slops = listOf(0, -1).map { touchSurfaceOf(3, 1080, 2400, ViewTouch(-1, 400), it).touchSlopPx }

        assertEquals(listOf(32, 32), slops)
    }

    @Test
    fun aLongPressTimeNotGivenIsTheShortest() {
        val times = listOf(0, -1).map { touchSurfaceOf(3, 1080, 2400, ViewTouch(24, it), 480).longPressTimeoutMs }

        assertEquals(listOf(1, 1), times)
    }
}
