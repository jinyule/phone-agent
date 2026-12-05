// The secureSettings rule reads the privileged module's debug sources too, as the app's.
package dev.phoneagent.privileged

internal fun privilegedDebugWrites(resolver: android.content.ContentResolver) {
    android.provider.Settings.Secure
        .putFloat(resolver, "accessibility_enabled", 1f)
}
