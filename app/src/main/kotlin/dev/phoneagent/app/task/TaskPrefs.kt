package dev.phoneagent.app.task

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * The user's choice of where tasks run, in the app's preferences: [onMain], tasks run on the main
 * display in front of the user even when an agent display could be had. The first read loads the
 * file: read off the main thread. A write once it is loaded changes it at once and saves it to disk
 * in the background.
 */
internal class TaskPrefs(
    context: Context,
) {
    private val prefs: SharedPreferences by lazy {
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    }

    /** Whether tasks run on the main display by the user's choice; `false` until the user sets it. */
    var onMain: Boolean
        get() = prefs.getBoolean(ON_MAIN, false)
        set(value) = prefs.edit { putBoolean(ON_MAIN, value) }

    private companion object {
        const val NAME = "tasks"
        const val ON_MAIN = "run_on_main_display"
    }
}
