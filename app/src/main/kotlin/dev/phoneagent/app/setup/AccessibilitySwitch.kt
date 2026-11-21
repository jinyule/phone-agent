package dev.phoneagent.app.setup

import android.provider.Settings
import android.util.Log

/** What turning our accessibility service on in the settings came to (design §4.1). */
internal enum class SwitchResult {
    /** Listed and switched on: the read back has ours, and every service listed before. */
    ON,

    /** The system refused a write: this app may not write secure settings, or not any more. */
    REFUSED,

    /** The read back did not have what was written, twice: changed meanwhile, or not taken. */
    NOT_KEPT,
}

/**
 * Turns our accessibility service, the class [className] of [packageName], on in [settings]
 * (design §4.1): adds it to `enabled_accessibility_services` at the end, keeping every other entry
 * where it is, and sets `accessibility_enabled` to 1; neither is written when it holds already.
 * Then it reads both back. A read back without ours or without an entry listed before (the user
 * may change the list in the settings meanwhile) is tried once more, from what it reads then.
 *
 * Only the settings: whether the system binds the service is not this one's to tell. Blocking, as
 * it reads and writes the settings provider.
 */
internal class AccessibilitySwitch(
    private val settings: SecureSettings,
    private val packageName: String,
    private val className: String,
) {
    fun turnOn(): SwitchResult =
        try {
            if (written() || written()) SwitchResult.ON else SwitchResult.NOT_KEPT
        } catch (refused: SecurityException) {
            // The message names the permission and the caller: only the class.
            Log.w(TAG, "may not write the accessibility settings: ${refused.javaClass.name}")
            SwitchResult.REFUSED
        }

    /** One write from what the settings hold now; whether the read back has it. */
    private fun written(): Boolean {
        val before = settings.string(LIST)
        val listed =
            AccessibilityList.withService(before, packageName, className)?.let {
                settings.putString(WrittenSetting.ACCESSIBILITY_SERVICES, it)
            }
        val enabled =
            if (settings.int(ENABLED, 0) == 1) null else settings.putInt(WrittenSetting.ACCESSIBILITY_ENABLED, 1)
        return listed != false &&
            enabled != false &&
            AccessibilityList.kept(before, settings.string(LIST), packageName, className) &&
            settings.int(ENABLED, 0) == 1
    }
}

private const val LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
private const val ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
private const val TAG = "PhoneAgentSetup"
