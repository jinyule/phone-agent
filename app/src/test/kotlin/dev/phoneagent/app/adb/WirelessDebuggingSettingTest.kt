package dev.phoneagent.app.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.atomic.AtomicBoolean

/** Reading `adb_wifi_enabled`, which some releases do not let apps read; the setup reads it at every change. */
@RunWith(RobolectricTestRunner::class)
class WirelessDebuggingSettingTest {
    @Test
    fun `the setting reads as on, off, or unknown when unset`() {
        val logged = AtomicBoolean(false)
        assertEquals(
            listOf(true, false, null),
            listOf(1, 0, -1).map { value -> WirelessDebuggingSetting.read(logged) { value } },
        )
    }

    @Test
    fun `a setting this app may not read is unknown, logged once and by the failure's class only`() {
        ShadowLog.clear()
        val logged = AtomicBoolean(false)
        val reads =
            List(READS) {
                WirelessDebuggingSetting.read(logged) { throw SecurityException("denied for uid 10123 at $SECRET") }
            }
        assertEquals(List(READS) { null }, reads)
        val lines = ShadowLog.getLogsForTag("PhoneAgentBuiltinAdb")
        assertEquals(listOf("cannot read adb_wifi_enabled: java.lang.SecurityException"), lines.map { it.msg })
        assertNull(lines.single().throwable)
    }
}

private const val READS = 3

/** Stands for what a failure's message may hold. */
private const val SECRET = "192.0.2.7:37000"
