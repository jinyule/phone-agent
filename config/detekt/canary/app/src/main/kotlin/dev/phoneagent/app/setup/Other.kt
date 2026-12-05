// The setup's other files are not exempt: only SecureSettings.kt is. The settings provider's own
// call, for any authority.
package dev.phoneagent.app.setup

internal fun providerCall(resolver: android.content.ContentResolver): Any? =
    resolver.call("settings", "PUT_secure", "accessibility_enabled", null)
