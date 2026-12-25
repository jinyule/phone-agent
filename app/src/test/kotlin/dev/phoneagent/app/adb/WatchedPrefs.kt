package dev.phoneagent.app.adb

import android.content.SharedPreferences

/**
 * [prefs], telling [reading] of each boolean read and keeping how each edit was written: in tests
 * `apply` is on the disk about as soon as `commit`, so the file does not tell them apart.
 */
internal class WatchedPrefs(
    private val prefs: SharedPreferences,
    private val reading: () -> Unit = {},
) : SharedPreferences by prefs {
    /** For each edit, in order: `commit`, on the disk as it returns, or `apply`, some time later. */
    val writes = mutableListOf<String>()

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean {
        reading()
        return prefs.getBoolean(key, defValue)
    }

    override fun edit(): SharedPreferences.Editor = WatchedEditor(prefs.edit())

    private inner class WatchedEditor(
        private val editor: SharedPreferences.Editor,
    ) : SharedPreferences.Editor by editor {
        override fun commit(): Boolean {
            writes += "commit"
            return editor.commit()
        }

        override fun apply() {
            writes += "apply"
            editor.apply()
        }
    }
}
