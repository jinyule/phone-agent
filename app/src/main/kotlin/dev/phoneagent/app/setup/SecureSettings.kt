package dev.phoneagent.app.setup

import android.content.ContentResolver
import android.provider.Settings

/**
 * The secure settings the setup writes, and no other (design §10.3): with WRITE_SECURE_SETTINGS
 * held, what the app may write is named here.
 */
internal enum class WrittenSetting(
    /** Its name in `Settings.Secure`. */
    val key: String,
) {
    /** The accessibility services turned on: `package/class` names joined by ':'. */
    ACCESSIBILITY_SERVICES(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),

    /** Whether accessibility is on: 1 or 0. */
    ACCESSIBILITY_ENABLED(Settings.Secure.ACCESSIBILITY_ENABLED),
}

/**
 * The secure settings the setup reads and writes (design §4.1, §10.1): [AndroidSecureSettings] on
 * the phone, a map in tests. Only this file ([AndroidSecureSettings]) writes settings (the gate is
 * `verify<Variant>SettingsWriters`; detekt's `ForbiddenMethodCall/secureSettings` warns earlier),
 * and only those [WrittenSetting] names. A write needs
 * WRITE_SECURE_SETTINGS: without it, it throws SecurityException.
 */
internal interface SecureSettings {
    /** The setting [name], or `null` when it is not set. */
    fun string(name: String): String?

    /** The setting [name] as a number, or [default] when it is not set or is no number. */
    fun int(
        name: String,
        default: Int,
    ): Int

    /** Sets [setting] to [value]; `false` when the system did not take it. */
    fun putString(
        setting: WrittenSetting,
        value: String,
    ): Boolean

    /** Sets [setting] to [value]; `false` when the system did not take it. */
    fun putInt(
        setting: WrittenSetting,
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
        setting: WrittenSetting,
        value: String,
    ): Boolean = Settings.Secure.putString(resolver, setting.key, value)

    override fun putInt(
        setting: WrittenSetting,
        value: Int,
    ): Boolean = Settings.Secure.putInt(resolver, setting.key, value)
}
