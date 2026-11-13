@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.service

import android.hardware.display.DisplayManager
import android.os.Looper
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

    private fun windowsOf(manager: WindowManager): List<View> = Shadow.extract<ShadowWindowManagerImpl>(manager).views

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
