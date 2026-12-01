@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.service

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.View
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowWindowManagerImpl

/** The capability probe's window (WP14 B, risk ★1): what is added, where, and that it goes again. */
@RunWith(AndroidJUnit4::class)
class ProbeWindowTest {
    private val service = Robolectric.buildService(AgentAccessibilityService::class.java).create().get()
    private val main = Handler(Looper.getMainLooper())

    private fun windowsOf(manager: WindowManager): List<View> = Shadow.extract<ShadowWindowManagerImpl>(manager).views

    @Test(timeout = 60_000)
    fun aTransparentPixelThatTakesNoFocusButTouchesSoAccessibilityReportsItOnTheProbeDisplayOnly() {
        val probe = ShadowDisplayManager.addDisplay("w360dp-h720dp")
        val display = service.getSystemService(DisplayManager::class.java).getDisplay(probe)
        val manager = service.createDisplayContext(display).getSystemService(WindowManager::class.java)
        val onMain = service.getSystemService(WindowManager::class.java)

        val shown = ProbeWindow.show(service, display, main)
        val views = windowsOf(manager)
        val params = views.single().layoutParams as WindowManager.LayoutParams
        val mainWhileShown = windowsOf(onMain).size
        (shown as ProbeOverlay.Shown).close()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(1, 1), listOf(params.width, params.height))
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params.type)
        assertEquals(PixelFormat.TRANSLUCENT, params.format)
        assertTrue("takes no focus", params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        // Accessibility leaves untouchable windows out of the windows it reports (WP14 B, checked on the device).
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertEquals(
            probe,
            views
                .single()
                .context.display.displayId,
        )
        assertEquals(0, mainWhileShown)
        assertTrue("removed again", windowsOf(manager).isEmpty())
    }

    @Test(timeout = 60_000)
    fun theMainDisplayNeverGetsTheProbeWindow() {
        val mainDisplay = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

        val shown = ProbeWindow.show(service, mainDisplay, main)

        assertTrue("refused: $shown", shown is ProbeOverlay.Refused)
        assertTrue(windowsOf(service.getSystemService(WindowManager::class.java)).isEmpty())
    }

    @Test(timeout = 60_000)
    fun aProbeWindowShownAfterItsCallerWasCancelledIsRemovedAtOnce() =
        runTest {
            val probe = ShadowDisplayManager.addDisplay("w360dp-h720dp")
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(probe)
            val manager = service.createDisplayContext(display).getSystemService(WindowManager::class.java)
            val host = ServiceScreenHost(service)
            val looper = shadowOf(Looper.getMainLooper())
            // The same call left alone shows the window until it is closed.
            val kept = async { host.showProbeWindow(probe) }
            runCurrent()
            looper.idle()
            val shownWhileKept = windowsOf(manager).size
            (kept.await() as ProbeOverlay.Shown).close()
            looper.idle()

            val asking = launch { host.showProbeWindow(probe) }
            runCurrent()

            asking.cancel()
            // The window is added on the main thread only now, after the caller is gone.
            looper.idle()

            assertEquals(1, shownWhileKept)
            assertTrue("no window left on the probe display", windowsOf(manager).isEmpty())
        }
}
