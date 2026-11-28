package dev.phoneagent.app.service

import android.util.Size
import android.view.ViewConfiguration
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowDisplayManager

/** How the accessibility service says a display takes touches. */
@RunWith(AndroidJUnit4::class)
class ServiceTouchTest {
    private val service = Robolectric.buildService(AgentAccessibilityService::class.java).create().get()
    private val host = ServiceScreenHost(service)

    @Test(timeout = 60_000)
    fun eachDisplaySaysTheTouchSlopAtItsOwnDensityAndTheLongPressTime() {
        // Robolectric's ViewConfiguration has base values of its own (16 dp, 500 ms), not
        // Android's 8 dp and 400 ms: what counts is that the slop is scaled by the density of the
        // display asked about, 3x and 4x here, and that the long-press time is the device's.
        val threeX = ShadowDisplayManager.addDisplay("w360dp-h800dp-xxhdpi")
        val fourX = ShadowDisplayManager.addDisplay("w360dp-h800dp-xxxhdpi")

        val three = checkNotNull(host.touchOf(threeX, Size(1080, 2400)))
        val four = checkNotNull(host.touchOf(fourX, Size(1440, 3200)))

        assertEquals(listOf(1080, 2400, 1440, 3200), listOf(three.widthPx, three.heightPx, four.widthPx, four.heightPx))
        assertTrue("a slop at all: $three", three.touchSlopPx > 0)
        assertEquals("4x is 4/3 of 3x: $three, $four", three.touchSlopPx * 4, four.touchSlopPx * 3)
        val longPress = ViewConfiguration.getLongPressTimeout()
        assertEquals(listOf(longPress, longPress), listOf(three.longPressTimeoutMs, four.longPressTimeoutMs))
    }

    @Test(timeout = 60_000)
    fun aDisplayThatIsNotThereHasNone() {
        assertNull(host.touchOf(MISSING, Size(1080, 2400)))
    }

    private companion object {
        const val MISSING = 42
    }
}
