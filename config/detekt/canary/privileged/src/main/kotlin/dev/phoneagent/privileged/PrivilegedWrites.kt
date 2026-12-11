// The secureSettings rule reads the privileged module's main sources, which the app links and
// runs in its process: the table all three settings extend writes any of them by its URI, and a
// client of the settings provider (as acquireContentProviderClient gives one) calls it.
package dev.phoneagent.privileged

internal fun privilegedWrites(client: android.content.ContentProviderClient): List<Any?> =
    listOf(
        android.provider.Settings.NameValueTable
            .putString(null, "content://settings/secure", "x", "1"),
        client.call("PUT_secure", "accessibility_enabled", null),
    )
