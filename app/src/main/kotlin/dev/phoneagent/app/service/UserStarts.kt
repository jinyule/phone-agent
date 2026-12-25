package dev.phoneagent.app.service

import android.os.SystemClock

/**
 * Tells the accessibility service connected now that this app starts [packageName] for the user
 * ([dev.phoneagent.app.adapters.screen.UserTaps.ownLaunch]), so that a task on the background display
 * does not take what comes up for a spill and move it away. Called right before the start, which it
 * is timed by; [packageName] is the app whose activity shows the page. Returns what takes it back,
 * to be called when the start fails. Nothing is told with no service connected or no [packageName].
 */
internal fun vouchForUser(packageName: String?): () -> Unit {
    val taps = AgentAccessibility.host.value?.userTaps
    val launch = packageName?.let { taps?.ownLaunch(SystemClock.uptimeMillis(), it) }
    return { launch?.let { taps?.revoke(it) } }
}
