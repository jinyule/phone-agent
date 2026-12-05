// The secureSettings rule reads the app's debug sources: each way to write a global setting.
package dev.phoneagent.app

internal fun globalWrites(resolver: android.content.ContentResolver): List<Boolean> =
    listOf(
        android.provider.Settings.Global
            .putString(resolver, "adb_wifi_enabled", "1"),
        android.provider.Settings.Global
            .putInt(resolver, "adb_wifi_enabled", 1),
        android.provider.Settings.Global
            .putLong(resolver, "adb_wifi_enabled", 1L),
        android.provider.Settings.Global
            .putFloat(resolver, "adb_wifi_enabled", 1f),
    )
