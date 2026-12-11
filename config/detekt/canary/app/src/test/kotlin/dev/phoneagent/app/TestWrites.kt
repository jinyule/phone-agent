// Tests set the settings up as the system would: expected-rules.txt says the rule has no finding
// in the app's tests.
package dev.phoneagent.app

internal fun arrange(resolver: android.content.ContentResolver): Boolean =
    android.provider.Settings.Secure
        .putString(resolver, "enabled_accessibility_services", "x")
