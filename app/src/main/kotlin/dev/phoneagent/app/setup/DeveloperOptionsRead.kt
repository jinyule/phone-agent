package dev.phoneagent.app.setup

import android.content.ContentResolver
import android.os.Build
import android.provider.Settings
import dev.phoneagent.app.adb.WirelessDebuggingSetting

/**
 * The first SDK where `development_settings_enabled` may read 0 to this app whatever it is: Android
 * 17 has the system give every app 0 for it where the platform turns that on, whatever the app's
 * target SDK or permissions. Below it, 0 is off.
 */
internal const val REDACTING_SDK = 37

/** Whether the developer options are on, as far as this app can tell ([readDeveloperOptions]). */
internal enum class DeveloperOptionsRead {
    /** On: `development_settings_enabled` reads 1, or wireless debugging, which is in them, is on. */
    ON,

    /** Off: neither, below [REDACTING_SDK]. */
    OFF,

    /** Neither from [REDACTING_SDK], where the system may hide that they are on. */
    UNKNOWN,
}

/**
 * The developer options as read now, on [sdk]. Wireless debugging reading on says they are on, as
 * the settings turn it off with them; unset or unreadable, it says nothing.
 */
internal fun readDeveloperOptions(
    resolver: ContentResolver,
    sdk: Int = Build.VERSION.SDK_INT,
): DeveloperOptionsRead {
    val on = Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    return when {
        on || WirelessDebuggingSetting.read(resolver) == true -> DeveloperOptionsRead.ON
        sdk >= REDACTING_SDK -> DeveloperOptionsRead.UNKNOWN
        else -> DeveloperOptionsRead.OFF
    }
}
