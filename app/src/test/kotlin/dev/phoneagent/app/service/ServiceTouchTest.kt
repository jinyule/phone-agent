package dev.phoneagent.app.service

import android.os.StrictMode
import android.os.strictmode.Violation
import android.util.Size
import android.view.ViewConfiguration
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.TouchSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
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

        val three = host.touchOf(threeX, Size(1080, 2400))
        val four = host.touchOf(fourX, Size(1440, 3200))

        assertNotNull("the 3x display says how it takes touches", three)
        assertNotNull("the 4x display says how it takes touches", four)
        assertEquals(500, ViewConfiguration.getLongPressTimeout())
        assertEquals("16 dp at 3x", TouchSurface(1080, 2400, 48, 500), three)
        assertEquals("16 dp at 4x", TouchSurface(1440, 3200, 64, 500), four)
    }

    @Test(timeout = 60_000)
    fun theSlopIsReadThroughAContextOfTheDisplaysConfigurationAsViewConfigurationAsks() {
        val threeX = ShadowDisplayManager.addDisplay("w360dp-h800dp-xxhdpi")
        val seen = ArrayList<Violation>()
        val old = StrictMode.getVmPolicy()
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy
                .Builder()
                .detectIncorrectContextUse()
                .penaltyListener(Runnable::run) { seen += it }
                .build(),
        )
        val touch =
            try {
                host.touchOf(threeX, Size(1080, 2400))
            } finally {
                StrictMode.setVmPolicy(old)
            }

        assertEquals(emptyList<String>(), seen.map { it.javaClass.simpleName })
        assertEquals(TouchSurface(1080, 2400, 48, 500), touch)
    }

    @Test(timeout = 60_000)
    fun aDisplayThatIsNotThereIsUnavailable() {
        val error = assertThrows(ScreenUnavailableException::class.java) { host.touchOf(MISSING, Size(1080, 2400)) }

        assertEquals("display 42 does not exist", error.message)
    }

    private companion object {
        const val MISSING = 42
    }
}
