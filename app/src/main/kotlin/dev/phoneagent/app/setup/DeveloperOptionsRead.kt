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
    /** The master switch reads 1, or from [REDACTING_SDK], wireless debugging reads on. */
    ON,

    /** Below [REDACTING_SDK], the master switch does not read 1. */
    OFF,

    /** From [REDACTING_SDK], neither setting reads on and the master switch may be hidden. */
    UNKNOWN,
}

/**
 * Below [REDACTING_SDK], only the master switch is authoritative: Settings turns it off before
 * clearing wireless debugging. From [REDACTING_SDK], a master switch that reads off may be hidden,
 * so wireless debugging reading on is treated as [DeveloperOptionsRead.ON]. That reading can also
 * occur during the same shutdown transition, which is indistinguishable from a hidden switch.
 */
internal fun readDeveloperOptions(
    resolver: ContentResolver,
    sdk: Int = Build.VERSION.SDK_INT,
): DeveloperOptionsRead {
    val on = Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    return when {
        on -> DeveloperOptionsRead.ON
        sdk < REDACTING_SDK -> DeveloperOptionsRead.OFF
        WirelessDebuggingSetting.read(resolver) == true -> DeveloperOptionsRead.ON
        else -> DeveloperOptionsRead.UNKNOWN
    }
}
