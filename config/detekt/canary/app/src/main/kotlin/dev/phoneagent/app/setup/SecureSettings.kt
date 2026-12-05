// The one exempt file: expected-rules.txt says the rule has no finding here.
package dev.phoneagent.app.setup

internal fun exemptWrite(resolver: android.content.ContentResolver): Boolean =
    android.provider.Settings.Secure
        .putString(resolver, "enabled_accessibility_services", "x")
