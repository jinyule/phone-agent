package dev.phoneagent.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Handler
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.core.ExcludeFromCoverage

/**
 * The capability probe's window: 1x1, transparent, no focus, an overlay of the accessibility
 * service, on the probe display only. It takes touches: the system reports to accessibility only
 * the windows that can be touched (WindowsForAccessibility), so an untouchable window would never
 * show among the service's windows and the probe could never pass (WP14 B, device run3 and
 * experiment-touchable-overlay). Nothing touches it: the probe display is not the user's screen,
 * the probe injects nothing, and the window goes within the probe's wait.
 */
@ExcludeFromCoverage(
    reason =
        "the refusals come from the system's window manager; layout and placement are in ProbeWindowTest, " +
            "the refusals checked on the device (WP14 B scenario 0)",
)
internal object ProbeWindow {
    private const val TAG = "PhoneAgentProbeWindow"
    private const val TYPE = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private const val FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

    /**
     * Shows the window on [display], never the main display; must run on [main], the service's
     * main thread, which also removes it when [ProbeOverlay.Shown] is closed. Whatever the system
     * throws on the way (a display that is gone or not trusted, a ROM that refuses the overlay) is
     * [ProbeOverlay.Refused] with it.
     */
    @Suppress("TooGenericExceptionCaught") // System and vendor code: any refusal is the probe's answer.
    fun show(
        service: AccessibilityService,
        display: Display,
        main: Handler,
    ): ProbeOverlay =
        try {
            added(service, display, main)
        } catch (refused: RuntimeException) {
            // BadTokenException, InvalidDisplayException, a vendor's own: the window is not there.
            Log.w(TAG, "the probe window was not shown on display ${display.displayId}", refused)
            ProbeOverlay.Refused("$refused")
        }

    private fun added(
        service: AccessibilityService,
        display: Display,
        main: Handler,
    ): ProbeOverlay {
        val context = service.createDisplayContext(display).createWindowContext(TYPE, null)
        val on = context.display.displayId
        val manager = context.getSystemService(WindowManager::class.java)
        return when {
            display.displayId == Display.DEFAULT_DISPLAY || on != display.displayId -> {
                ProbeOverlay.Refused("the window would be on display $on, not on probe display ${display.displayId}")
            }

            manager == null -> {
                ProbeOverlay.Refused("no window manager on display ${display.displayId}")
            }

            else -> {
                val view = View(context)
                manager.addView(view, WindowManager.LayoutParams(1, 1, TYPE, FLAGS, PixelFormat.TRANSLUCENT))
                ProbeOverlay.Shown { main.post { remove(manager, view) } }
            }
        }
    }

    private fun remove(
        manager: WindowManager,
        view: View,
    ) {
        try {
            manager.removeViewImmediate(view)
        } catch (detached: IllegalArgumentException) {
            // Already removed with its display.
            Log.w(TAG, "the probe window was already gone", detached)
        }
    }
}
