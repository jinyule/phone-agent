// The secureSettings rule reads the app's main sources: each way to write a secure setting but the
// two in privileged's debug and release sources, one finding each (expected-rules.txt names them
// one by one).
package dev.phoneagent.app

internal fun secureWrites(resolver: android.content.ContentResolver) {
    android.provider.Settings.Secure
        .putString(resolver, "enabled_accessibility_services", "x")
    android.provider.Settings.Secure
        .putInt(resolver, "accessibility_enabled", 1)
    android.provider.Settings.Secure
        .putLong(resolver, "accessibility_enabled", 1L)
}
