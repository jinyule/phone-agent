package dev.phoneagent.app.setup

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The secure settings as the system has them, through Robolectric's settings (design §10.2). */
@RunWith(AndroidJUnit4::class)
class AndroidSecureSettingsTest {
    private val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver
    private val settings = AndroidSecureSettings(resolver)

    @Test
    fun `what it writes is what the system reads back`() {
        assertTrue(settings.putString(WrittenSetting.ACCESSIBILITY_SERVICES, SERVICES))
        assertTrue(settings.putInt(WrittenSetting.ACCESSIBILITY_ENABLED, 1))
        assertEquals(SERVICES, Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
        assertEquals(1, Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0))
    }

    @Test
    fun `it reads what the system has`() {
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, SERVICES)
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertEquals(SERVICES, settings.string(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
        assertEquals(1, settings.int(Settings.Secure.ACCESSIBILITY_ENABLED, 0))
    }

    @Test
    fun `a setting not set is null, or the default, as is one that is no number`() {
        assertNull(settings.string(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
        assertEquals(7, settings.int(Settings.Secure.ACCESSIBILITY_ENABLED, 7))
        Settings.Secure.putString(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, "on")
        assertEquals(7, settings.int(Settings.Secure.ACCESSIBILITY_ENABLED, 7))
    }

    @Test
    fun `only the accessibility services and switch can be written`() {
        val keys = listOf(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, Settings.Secure.ACCESSIBILITY_ENABLED)
        assertEquals(keys, WrittenSetting.entries.map { it.key })
    }

    private companion object {
        const val SERVICES = "com.example/.Reader:dev.phoneagent/dev.phoneagent.app.a11y.Agent"
    }
}
