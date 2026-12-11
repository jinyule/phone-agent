// Outside the paths the secureSettings rule reads: expected-rules.txt says it has no finding here,
// so it cannot pass by reading the whole canary.
package canary.unscoped

internal fun unscopedWrite(resolver: android.content.ContentResolver): Boolean =
    android.provider.Settings.Secure.putString(resolver, "enabled_accessibility_services", "x")
