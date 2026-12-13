package dev.phoneagent.app.ui.chat

import android.view.Display
import dev.phoneagent.app.adapters.screen.ScreenReader
import dev.phoneagent.app.service.AgentAccessibility
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long [MainDisplayReturn] waits for the main display once the app left it, checked as it is
 * built: at most [limitMs] in all; the display counts as settled once the same window of another
 * app has been on top for [quietMs], read every [pollMs].
 */
internal data class ReturnTimings(
    val limitMs: Long = 2_000,
    val quietMs: Long = 300,
    val pollMs: Long = 50,
) {
    init {
        require(limitMs in 1..MAX_LIMIT_MS) { "limitMs must be in 1..$MAX_LIMIT_MS, got $limitMs" }
        require(quietMs in 0..limitMs) { "quietMs must be in 0..limitMs ($limitMs), got $quietMs" }
        require(pollMs in 1..limitMs) { "pollMs must be in 1..limitMs ($limitMs), got $pollMs" }
    }
}

/** The longest [ReturnTimings.limitMs]: the task waits for the answer meanwhile. */
private const val MAX_LIMIT_MS = 10_000L

/** The top-most application window on the main display: its [window] id and the [pkg] of its root. */
internal data class MainFront(
    val window: Int,
    val pkg: String,
)

/**
 * Gives the main display back before an answer that lets a task on it act on the phone again (an
 * approval, a handoff done) goes to the task: the app, which the user opened to answer, moves its
 * task to the back ([leave]), and the answer waits until the main display shows another app's
 * window on top and has settled ([ReturnTimings]), or [ReturnTimings.limitMs] passed. What shows
 * then is the task's again: the policy judges the call on it, as on any screen read after an
 * approval, so this decides nothing of what runs.
 *
 * [front] reads the main display's top-most application window, `null` when it cannot (no
 * accessibility service, no readable window); a blocking call, made on [io]. [ownPackage] is this
 * app's.
 */
internal class MainDisplayReturn(
    private val ownPackage: String,
    private val timings: ReturnTimings = ReturnTimings(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val front: () -> MainFront? = ::mainFront,
) {
    /**
     * Calls [leave] (moving the app's task to the back; `false` when it did not move) and, when it
     * moved, waits as the class says. Returns whether another app's window settled on top in time.
     */
    suspend fun leave(leave: () -> Boolean): Boolean = leave() && settled()

    private suspend fun settled(): Boolean =
        withTimeoutOrNull(timings.limitMs) {
            var last: MainFront? = null
            var quiet = 0L
            while (true) {
                val now = withContext(io) { front() }
                val other = now != null && now.pkg != ownPackage
                quiet = if (other && now == last) quiet + timings.pollMs else 0
                if (other && quiet >= timings.quietMs) break
                last = now
                delay(timings.pollMs)
            }
            true
        } ?: false
}

/** The main display's top-most application window whose package can be read, from the accessibility service. */
private fun mainFront(): MainFront? {
    val host = AgentAccessibility.host.value ?: return null
    return ScreenReader.topApp(host.windowsOn(Display.DEFAULT_DISPLAY))?.let { (window, pkg) ->
        MainFront(window.id, pkg)
    }
}
