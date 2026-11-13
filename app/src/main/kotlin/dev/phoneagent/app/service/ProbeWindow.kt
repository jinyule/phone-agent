package dev.phoneagent.app.service

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import androidx.annotation.RequiresApi
import dev.phoneagent.core.ExcludeFromCoverage

/** The capability probe's window: 1x1, no touch, no focus, an overlay of the accessibility service. */
@ExcludeFromCoverage(
    reason = "needs a display the system's window manager knows; checked on the device (WP14 B scenario 1)",
)
@RequiresApi(Build.VERSION_CODES.R)
internal object ProbeWindow {
    private const val TAG = "PhoneAgentProbeWindow"
    private const val TYPE = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    private const val FLAGS =
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE

    /**
     * Shows the window on [display]; must run on [main], the service's main thread, which also
     * removes it when the handle is closed. `null` when the window manager refused it.
     */
    fun show(
        service: AccessibilityService,
        display: Display,
        main: Handler,
    ): AutoCloseable? {
        val context = service.createDisplayContext(display).createWindowContext(TYPE, null)
        val manager = context.getSystemService(WindowManager::class.java)
        val view = View(context)
        val shown = manager?.let { added(it, view) } == true
        return if (shown) AutoCloseable { main.post { remove(checkNotNull(manager), view) } } else null
    }

    private fun added(
        manager: WindowManager,
        view: View,
    ): Boolean =
        try {
            manager.addView(view, WindowManager.LayoutParams(1, 1, TYPE, FLAGS, PixelFormat.TRANSLUCENT))
            true
        } catch (refused: WindowManager.BadTokenException) {
            // The display has no room for an overlay of this service (gone, or not trusted).
            Log.w(TAG, "the probe window was refused on display ${view.display?.displayId}", refused)
            false
        } catch (gone: WindowManager.InvalidDisplayException) {
            // The display went away before the window was added.
            Log.w(TAG, "the probe window's display is gone", gone)
            false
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
