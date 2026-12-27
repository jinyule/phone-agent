package dev.phoneagent.app.service

import android.app.Activity
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Whether the user has this app in front of them: one of its activities is resumed. Registered with
 * the application as the process starts, before any activity. Main thread only, except [state].
 */
internal class AppFront : ActivityLifecycleCallbacks {
    private val current = MutableStateFlow(FrontState())

    /** Where the app is now. */
    val state: StateFlow<FrontState> = current.asStateFlow()

    /** The activity in front, `null` while the app is not. */
    var activity: Activity? = null
        private set

    override fun onActivityResumed(activity: Activity) {
        this.activity = activity
        current.update { it.copy(inFront = true) }
    }

    override fun onActivityPaused(activity: Activity) {
        // The next activity of this app may have resumed first: then the app is still in front.
        val stays = this.activity !== activity
        if (!stays) this.activity = null
        current.update { FrontState(inFront = stays, pauses = it.pauses + 1) }
    }

    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        outState: Bundle,
    ) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit
}

/**
 * @property inFront whether an activity of this app is resumed.
 * @property pauses how many times one was paused so far; it only grows, so a pause is seen also
 *   when the app is back in front by then.
 */
internal data class FrontState(
    val inFront: Boolean = false,
    val pauses: Long = 0,
)
