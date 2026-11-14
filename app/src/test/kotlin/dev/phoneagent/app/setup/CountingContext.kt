package dev.phoneagent.app.setup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [base] as its own application context, recording each SharedPreferences it opens (`name@thread`,
 * in [opened]) and the change listeners registered on them now ([listeners]). Unlike the
 * preferences themselves, it holds those listeners strongly.
 */
internal class CountingContext(
    base: Context,
) : ContextWrapper(base) {
    val opened = CopyOnWriteArrayList<String>()
    val listeners: MutableSet<SharedPreferences.OnSharedPreferenceChangeListener> = ConcurrentHashMap.newKeySet()

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(
        name: String?,
        mode: Int,
    ): SharedPreferences {
        opened += "$name@${Thread.currentThread().name}"
        return Counted(super.getSharedPreferences(name, mode))
    }

    private inner class Counted(
        private val prefs: SharedPreferences,
    ) : SharedPreferences by prefs {
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) {
            listeners += listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener,
        ) {
            listeners -= listener
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
}
