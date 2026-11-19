package dev.phoneagent.app.setup

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/** [AccessibilitySwitch] over settings in a map (design §4.1). */
@RunWith(RobolectricTestRunner::class)
class AccessibilitySwitchTest {
    private fun switch(settings: SecureSettings) = AccessibilitySwitch(settings, PACKAGE, CLASS)

    @Test
    fun `from nothing, ours is listed and accessibility switched on`() {
        val settings = MapSecureSettings()
        assertEquals(SwitchResult.ON, switch(settings).turnOn())
        assertEquals(listOf("$LIST=$OURS", "$ENABLED=1"), settings.writes)
    }

    @Test
    fun `every other service stays, in its place, and ours goes at the end`() {
        val settings = MapSecureSettings(LIST to "a/.A:b/b.B", ENABLED to "1")
        assertEquals(SwitchResult.ON, switch(settings).turnOn())
        assertEquals(listOf("$LIST=a/.A:b/b.B:$OURS"), settings.writes)
    }

    @Test
    fun `what holds already is not written`() {
        val rows =
            listOf(
                Triple("listed and on", MapSecureSettings(LIST to "a/.A:$OURS", ENABLED to "1"), emptyList()),
                Triple(
                    "listed short and on",
                    MapSecureSettings(LIST to "$PACKAGE/.Agent", ENABLED to "1"),
                    emptyList(),
                ),
                Triple("listed, off", MapSecureSettings(LIST to OURS, ENABLED to "0"), listOf("$ENABLED=1")),
                Triple("on, not listed", MapSecureSettings(LIST to "a/.A", ENABLED to "1"), listOf("$LIST=a/.A:$OURS")),
            ).map { (label, settings, want) ->
                val result = switch(settings).turnOn()
                Triple(label, result to settings.writes.toList(), SwitchResult.ON to want)
            }
        assertRows(rows)
    }

    @Test
    fun `a list changed meanwhile is read again and written once more`() {
        val settings = MapSecureSettings(LIST to "a/.A:b/.B", ENABLED to "1")
        var changed = false
        settings.afterWrite = { name ->
            // The user's own write lands right after ours, from what they read before it.
            if (name == LIST && !changed) {
                changed = true
                settings.values[LIST] = "a/.A:c/.C"
            }
        }
        assertEquals(SwitchResult.ON, switch(settings).turnOn())
        assertEquals(listOf("$LIST=a/.A:b/.B:$OURS", "$LIST=a/.A:c/.C:$OURS"), settings.writes)
        assertEquals("a/.A:c/.C:$OURS", settings.values[LIST])
    }

    @Test
    fun `an entry that goes missing from the read back, not only ours, makes it read again`() {
        val settings = MapSecureSettings(LIST to "a/.A:b/.B", ENABLED to "1")
        // Another writer takes b out right after ours, and keeps ours.
        settings.afterWrite = { name -> if (name == LIST) settings.values[LIST] = "a/.A:$OURS" }
        assertEquals(SwitchResult.ON, switch(settings).turnOn())
        // Read before and after the write, then again: ours is there now, so nothing more is written.
        assertEquals(listOf(4, 1), listOf(settings.reads.count { it == LIST }, settings.writes.size))
    }

    @Test
    fun `writes the system does not take, or does not keep, are not on`() {
        val rows =
            listOf<Triple<String, (String, String) -> Boolean, Map<String, String>>>(
                Triple("list refused", { name, _ -> name != LIST }, mapOf(ENABLED to "1")),
                Triple("switch refused", { name, _ -> name != ENABLED }, mapOf(LIST to OURS)),
            ).map { (label, taken, want) ->
                val settings = MapSecureSettings()
                settings.taken = taken
                Triple(label, switch(settings).turnOn() to settings.values.toMap(), SwitchResult.NOT_KEPT to want)
            }
        val dropped = MapSecureSettings(ENABLED to "1")
        // Taken, but read back as before: a provider that drops it.
        dropped.afterWrite = { name -> if (name == LIST) dropped.values.remove(LIST) }
        assertRows(
            rows +
                Triple("list dropped", switch(dropped).turnOn() to dropped.writes.size, SwitchResult.NOT_KEPT to 2),
        )
    }

    @Test
    fun `without the permission it is refused, and only the failure's class is logged`() {
        val settings = MapSecureSettings(LIST to "a/.A")
        settings.refuse = true
        assertEquals(SwitchResult.REFUSED, switch(settings).turnOn())
        assertEquals(mapOf(LIST to "a/.A"), settings.values)
        assertEquals(
            listOf("may not write the accessibility settings: java.lang.SecurityException"),
            ShadowLog.getLogsForTag("PhoneAgentSetup").map { it.msg },
        )
    }

    private companion object {
        const val PACKAGE = "dev.phoneagent.test"
        const val CLASS = "dev.phoneagent.test.Agent"
        const val OURS = "$PACKAGE/$CLASS"
        const val LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        const val ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
    }
}
