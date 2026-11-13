package dev.phoneagent.app.setup

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
class SettingsLinksTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    /** The setup screens open the settings from their activity. */
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    @Test
    fun `each action opens its settings page, and a retry opens none`() {
        val rows =
            SetupAction.entries.map { action ->
                val intent = SettingsLinks.intentFor(action, PACKAGE)
                Triple("$action", intent?.let { it.action to it.data }, PAGES[action])
            }
        assertRows(rows)
    }

    @Test
    fun `the developer options are asked to highlight wireless debugging`() {
        val intent = SettingsLinks.intentFor(SetupAction.OPEN_DEVELOPER_OPTIONS, PACKAGE)!!
        val shown: Bundle? = intent.getBundleExtra(SettingsLinks.SHOW_FRAGMENT_ARGS)
        assertEquals(":settings:fragment_args_key", SettingsLinks.FRAGMENT_ARGS_KEY)
        assertEquals(":settings:show_fragment_args", SettingsLinks.SHOW_FRAGMENT_ARGS)
        assertEquals("toggle_adb_wireless", intent.getStringExtra(SettingsLinks.FRAGMENT_ARGS_KEY))
        assertEquals("toggle_adb_wireless", shown?.getString(SettingsLinks.FRAGMENT_ARGS_KEY))
    }

    @Test
    fun `a page this phone has opens as it is`() {
        handles(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        SettingsLinks.open(activity, SetupAction.OPEN_ACCESSIBILITY_SETTINGS)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity).nextStartedActivity.action)
    }

    @Test
    fun `a page this phone lacks opens the settings home instead`() {
        handles(Settings.ACTION_SETTINGS)
        SettingsLinks.open(activity, SetupAction.OPEN_DEVELOPER_OPTIONS)
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_SETTINGS, started.action)
        assertNull(started.extras)
    }

    @Test
    fun `without even a settings home nothing opens, and nothing breaks`() {
        shadowOf(app).checkActivities(true)
        SettingsLinks.open(activity, SetupAction.OPEN_WIFI_SETTINGS)
        assertNull(shadowOf(activity).nextStartedActivity)
        val logged = ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg }
        assertEquals(listOf("cannot open ${Settings.ACTION_SETTINGS} for OPEN_WIFI_SETTINGS"), logged)
    }

    @Test
    fun `a retry opens nothing`() {
        handles(Settings.ACTION_SETTINGS)
        SettingsLinks.open(activity, SetupAction.RETRY_LAUNCH)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    /** Makes this phone have an activity for [action]. */
    private fun handles(action: String) {
        val component = ComponentName("com.android.settings", "com.android.settings.Page$action")
        val packages = shadowOf(app.packageManager)
        packages.addActivityIfNotPresent(component)
        packages.addIntentFilterForActivity(
            component,
            IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) },
        )
    }

    private companion object {
        const val PACKAGE = "dev.phoneagent.test"

        val PAGES: Map<SetupAction, Pair<String, Uri?>?> =
            mapOf(
                SetupAction.OPEN_WIFI_SETTINGS to (Settings.ACTION_WIFI_SETTINGS to null),
                SetupAction.OPEN_DEVICE_INFO to (Settings.ACTION_DEVICE_INFO_SETTINGS to null),
                SetupAction.OPEN_DEVELOPER_OPTIONS to (Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to null),
                SetupAction.OPEN_ACCESSIBILITY_SETTINGS to (Settings.ACTION_ACCESSIBILITY_SETTINGS to null),
                SetupAction.OPEN_APP_INFO to
                    (Settings.ACTION_APPLICATION_DETAILS_SETTINGS to Uri.parse("package:$PACKAGE")),
                SetupAction.RETRY_LAUNCH to null,
            )
    }
}
