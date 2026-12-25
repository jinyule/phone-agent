package dev.phoneagent.app.task

import android.view.Display
import dev.phoneagent.app.adapters.screen.SurfaceLeases

/**
 * Keeps tasks away from the phone while the user signs in to ChatGPT, whose page in the browser may
 * show the account and a one-time code: no task starts or goes on ([TaskController.holdForSignIn]),
 * and the main display's lease in [leases] is held, so that a call which reaches a task's screen
 * port past the slot is refused before it reads or touches that display. Taken before the browser
 * is opened, and closed once the sign-in is over and this app is in front again.
 *
 * `null`, holding nothing, while a task is under way or a call of one, stopped or given up, is still
 * on the main display. Closing it again does nothing. Both on the controller's thread.
 */
internal fun TaskController.holdPhoneForSignIn(leases: SurfaceLeases = SurfaceLeases.PROCESS): AutoCloseable? {
    val slot = holdForSignIn()
    if (slot != null && !leases.take(Display.DEFAULT_DISPLAY)) {
        slot.close()
        return null
    }
    var held = slot != null
    return slot?.let {
        AutoCloseable {
            if (held) {
                held = false
                leases.give(Display.DEFAULT_DISPLAY)
                it.close()
            }
        }
    }
}
