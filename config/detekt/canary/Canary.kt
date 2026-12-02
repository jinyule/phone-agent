// Known-bad code. Not part of any module: `detektCanary` analyses it with the project config and
// `verifyDetektCanary` asserts that every rule in expected-rules.txt reports at least one finding.
package canary

import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException

public class UndocumentedCanary {
    public val undocumentedProperty: Int = 1

    public fun undocumentedFunction(): Int = undocumentedProperty
}

internal fun unsafeCall(text: String?): Int = text!!.length

internal fun globalLaunch() {
    GlobalScope.launch { delay(1) }
}

internal suspend fun swallowCancellation(): Result<Unit> = runCatching { delay(1) }

internal fun blocking(): Unit = runBlocking { delay(1) }

internal fun sleeping(): Unit = Thread.sleep(1)

internal fun emptyCatch(path: String) {
    try {
        throw IOException(path)
    } catch (e: IOException) {
    }
}

internal fun genericCatch(path: String): Int = try {
    path.length
} catch (e: Exception) {
    0
}

internal fun swallowedCause(path: String): Int = try {
    throw IOException(path)
} catch (e: IOException) {
    throw IllegalStateException("read failed")
}

internal enum class Light { RED, GREEN }

internal fun elseBranch(light: Light): Int = when (light) {
    Light.RED -> 1
    else -> 2
}

// Outside SecureSettings.kt, no code writes a secure or global setting (design §10.3): each way
// to, one finding each (expected-rules.txt names them one by one). The last two are the settings
// provider's own call, under Settings.*.put*: on the resolver, and on a client of the provider (as
// acquireContentProviderClient gives one).
internal fun secureWrites(
    resolver: android.content.ContentResolver,
    client: android.content.ContentProviderClient,
): List<Any?> =
    listOf(
        android.provider.Settings.Secure.putString(resolver, "enabled_accessibility_services", "x"),
        android.provider.Settings.Secure.putInt(resolver, "accessibility_enabled", 1),
        android.provider.Settings.Secure.putLong(resolver, "accessibility_enabled", 1L),
        android.provider.Settings.Secure.putFloat(resolver, "accessibility_enabled", 1f),
        resolver.call("settings", "PUT_secure", "accessibility_enabled", null),
        client.call("PUT_secure", "accessibility_enabled", null),
    )

internal fun globalWrites(resolver: android.content.ContentResolver): List<Boolean> =
    listOf(
        android.provider.Settings.Global.putString(resolver, "adb_wifi_enabled", "1"),
        android.provider.Settings.Global.putInt(resolver, "adb_wifi_enabled", 1),
        android.provider.Settings.Global.putLong(resolver, "adb_wifi_enabled", 1L),
        android.provider.Settings.Global.putFloat(resolver, "adb_wifi_enabled", 1f),
    )

// A system setting needs no grant of its own once the app holds WRITE_SECURE_SETTINGS (a
// configuration is written as system settings too); the table all three extend writes any of them
// by its URI.
internal fun otherWrites(resolver: android.content.ContentResolver): List<Boolean> =
    listOf(
        android.provider.Settings.System.putString(resolver, "screen_brightness", "10"),
        android.provider.Settings.System.putInt(resolver, "screen_brightness", 10),
        android.provider.Settings.System.putLong(resolver, "screen_off_timeout", 1L),
        android.provider.Settings.System.putFloat(resolver, "font_scale", 1f),
        android.provider.Settings.NameValueTable.putString(resolver, "content://settings/secure", "x", "1"),
        android.provider.Settings.System.putConfiguration(resolver, null),
    )

// The two deprecated writers, which return nothing.
internal fun deprecatedWrites(resolver: android.content.ContentResolver) {
    android.provider.Settings.System.setShowGTalkServiceStatus(resolver, true)
    android.provider.Settings.Secure.setLocationProviderEnabled(resolver, "gps", true)
}
