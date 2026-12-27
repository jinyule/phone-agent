package dev.phoneagent.app.service

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Whether the user has this app in front of them: one of its activities is resumed. One per
 * application ([of]), registered as the process starts, before any activity. Main thread only,
 * except [state].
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

    companion object {
        private var instance: Pair<Application, AppFront>? = null

        /** The application's of [context], as [follow]. */
        fun of(context: Context): AppFront = follow(context.applicationContext as Application)

        /** The one of [app], which sees its activities from the first call on. */
        fun follow(app: Application): AppFront =
            instance?.takeIf { it.first === app }?.second
                ?: AppFront().also {
                    app.registerActivityLifecycleCallbacks(it)
                    instance = app to it
                }
    }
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
