package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TrackedStateTest {
    @Test
    fun eachKindParsesAndWritesItselfTheSameWay() {
        val states =
            listOf(
                "setting:system/screen_off_timeout" to
                    TrackedState.Setting(SettingKey(Namespace.SYSTEM, "screen_off_timeout")),
                "setting:secure/accessibility_display_inversion_enabled" to
                    TrackedState.Setting(SettingKey(Namespace.SECURE, "accessibility_display_inversion_enabled")),
                "setting:global/airplane_mode_on" to
                    TrackedState.Setting(SettingKey(Namespace.GLOBAL, "airplane_mode_on")),
                "contact:测试-王五" to TrackedState.Contact("测试-王五"),
                "file:临时-1.txt" to TrackedState.File("临时-1.txt"),
                "alarm:06:45" to TrackedState.Alarm(6, 45),
                "alarm:23:59" to TrackedState.Alarm(23, 59),
                "alarm:00:00" to TrackedState.Alarm(0, 0),
                "web:shop-twins" to TrackedState.Web(WebPage.SHOP_TWINS),
            )
        for ((text, state) in states) {
            assertEquals(state, TrackedState.parse(text), text)
            assertEquals(text, state.text, text)
        }
    }

    @Test
    fun otherContactsHaveNoText() {
        assertNull(TrackedState.OtherContacts.text)
    }

    @Test
    fun everyTrackedSettingParses() {
        for (key in TRACKED_SETTINGS) assertEquals(TrackedState.Setting(key), TrackedState.parse("setting:$key"))
    }

    @Test
    fun whatNamesNoStateIsNull() {
        val texts =
            listOf(
                "",
                "setting",
                "settings:system/screen_off_timeout",
                "setting:system/screen_brightness",
                "setting:secure/screen_off_timeout",
                "setting:screen_off_timeout",
                "contact:王五",
                "contact:",
                "file:a/b.txt",
                "file:..",
                "alarm:6:45",
                "alarm:24:00",
                "alarm:12:60",
                "alarm:ab:cd",
                "alarm:12:30:00",
                "web:Cart",
                "web:",
                "contacts:others",
            )
        for (text in texts) assertNull(TrackedState.parse(text), text)
    }
}
