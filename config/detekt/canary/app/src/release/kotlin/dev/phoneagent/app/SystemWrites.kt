// The secureSettings rule reads the app's release sources: each way to write a system setting,
// which needs no grant of its own once the app holds WRITE_SECURE_SETTINGS (a configuration is
// written as system settings too).
package dev.phoneagent.app

internal fun systemWrites(resolver: android.content.ContentResolver) {
    android.provider.Settings.System
        .putString(resolver, "screen_brightness", "10")
    android.provider.Settings.System
        .putInt(resolver, "screen_brightness", 10)
    android.provider.Settings.System
        .putLong(resolver, "screen_off_timeout", 1L)
    android.provider.Settings.System
        .putFloat(resolver, "font_scale", 1f)
    android.provider.Settings.System
        .putConfiguration(resolver, null)
    android.provider.Settings.System
        .setShowGTalkServiceStatus(resolver, true)
}
