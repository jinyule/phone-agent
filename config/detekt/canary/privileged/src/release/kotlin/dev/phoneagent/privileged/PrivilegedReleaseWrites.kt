// The secureSettings rule reads the privileged module's release sources too, as the app's.
package dev.phoneagent.privileged

internal fun privilegedReleaseWrites(resolver: android.content.ContentResolver) {
    android.provider.Settings.Secure
        .setLocationProviderEnabled(resolver, "gps", true)
}
