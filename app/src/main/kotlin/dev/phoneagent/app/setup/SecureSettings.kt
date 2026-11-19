package dev.phoneagent.app.setup

import android.content.ContentResolver
import android.provider.Settings

/**
 * The secure settings the setup reads and writes (design §4.1, §10.1): [AndroidSecureSettings] on
 * the phone, a map in tests. Only this package writes settings (detekt's
 * `ForbiddenMethodCall/secureSettings`). A write needs WRITE_SECURE_SETTINGS: without it, it
 * throws SecurityException.
 */
internal interface SecureSettings {
    /** The setting [name], or `null` when it is not set. */
    fun string(name: String): String?

    /** The setting [name] as a number, or [default] when it is not set or is no number. */
    fun int(
        name: String,
        default: Int,
    ): Int

    /** Sets [name] to [value]; `false` when the system did not take it. */
    fun putString(
        name: String,
        value: String,
    ): Boolean

    /** Sets [name] to [value]; `false` when the system did not take it. */
    fun putInt(
        name: String,
        value: Int,
    ): Boolean
}

/** [SecureSettings] in `Settings.Secure`, through [resolver]. */
internal class AndroidSecureSettings(
    private val resolver: ContentResolver,
) : SecureSettings {
    override fun string(name: String): String? = Settings.Secure.getString(resolver, name)

    override fun int(
        name: String,
        default: Int,
    ): Int = Settings.Secure.getInt(resolver, name, default)

    override fun putString(
        name: String,
        value: String,
    ): Boolean = Settings.Secure.putString(resolver, name, value)

    override fun putInt(
        name: String,
        value: Int,
    ): Boolean = Settings.Secure.putInt(resolver, name, value)
}
