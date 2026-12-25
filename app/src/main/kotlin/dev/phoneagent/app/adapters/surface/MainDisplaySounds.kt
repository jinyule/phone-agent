package dev.phoneagent.app.adapters.surface

import android.view.Display
import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.ScreenHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Gives an app muted for the agent its sound back once a window of it shows on the main display,
 * where the user opened it ([HelperSurfaces.shownOnMain]): during a task, and after it, while its
 * agent display is kept. It follows the window changes the accessibility service connected now
 * reports ([ScreenHost.events]).
 *
 * A window that shows within the window of an action on an agent display may be an app that action
 * opened there ([SpillWatch]), not one the user did: it is looked at once that window ends
 * ([SurfaceConfig.spillWindowMs] at most). An app moved back meanwhile was muted again after it
 * showed, so it stays muted.
 */
internal class MainDisplaySounds(
    private val surfaces: HelperSurfaces,
    private val device: SurfaceDevice,
) {
    /** Follows the events until cancelled; what waits for the end of a window waits in [scope]. */
    suspend fun follow(scope: CoroutineScope) {
        device.accessibility.collectLatest { host ->
            // Never held up by a wait or a helper call: a collector that falls behind loses events.
            host?.events?.collect { event -> if (event.showsOnMain()) scope.launch { shown(event) } }
        }
    }

    private suspend fun shown(event: A11yEvent) {
        val packageName = event.packageName ?: return
        surfaces.spillWindowEnd(event.at)?.let { end -> delay(end + 1 - device.uptimeMs()) }
        surfaces.shownOnMain(packageName, event.at)
    }

    private fun A11yEvent.showsOnMain(): Boolean =
        displayId == Display.DEFAULT_DISPLAY && type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
}
