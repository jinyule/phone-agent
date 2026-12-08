package dev.phoneagent.app.setup

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Android 16, where 0 is off. */
private const val ANDROID_16 = 36

/** Android 17, where 0 may be the system hiding them. */
private const val ANDROID_17 = 37

/**
 * The developer options as read: `development_settings_enabled` at 1, or wireless debugging on,
 * is on; else off below Android 17 and unknown from it, where the system may give the app 0
 * whatever it is.
 */
@RunWith(RobolectricTestRunner::class)
class DeveloperOptionsReadTest {
    private val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver

    /** [name] to [value], or unset when `null`. */
    private fun put(
        name: String,
        value: Int?,
    ) {
        Settings.Global.putString(resolver, name, value?.toString())
    }

    @Test
    fun `each reading of the two settings on each release reads so`() {
        val developer = listOf(1, 0, null, 2)
        val wireless = listOf(1, 0, null)
        val cells =
            developer.flatMap { options ->
                wireless.flatMap { debugging ->
                    listOf(ANDROID_16, ANDROID_17).map { sdk -> Triple(options, debugging, sdk) }
                }
            }
        // Every cell is read before any fails, so each wrong one shows.
        val wrong =
            cells.mapNotNull { (options, debugging, sdk) ->
                put(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, options)
                put(WirelessDebuggingSetting.NAME, debugging)
                val expected =
                    when {
                        options == 1 || debugging == 1 -> DeveloperOptionsRead.ON
                        sdk == ANDROID_17 -> DeveloperOptionsRead.UNKNOWN
                        else -> DeveloperOptionsRead.OFF
                    }
                val read = readDeveloperOptions(resolver, sdk)
                "options=$options debugging=$debugging sdk=$sdk: $read, not $expected".takeIf { read != expected }
            }
        assertEquals(24, cells.size)
        assertEquals(emptyList<String>(), wrong)
    }
}
