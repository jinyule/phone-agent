package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.WebPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import kotlin.io.path.Path

class EvidenceJsonTest {
    private val file = Path("run/t/b-1/device-after.json")

    private val full =
        DeviceSnapshot(
            settings =
                mapOf(
                    SettingKey(Namespace.SYSTEM, "screen_off_timeout") to "60000",
                    SettingKey(Namespace.GLOBAL, "airplane_mode_on") to null,
                ),
            contacts = listOf(ContactRow("测试-张三", "zhang@example.com", null), ContactRow("测试-李四")),
            otherContacts = 3,
            files = setOf("keep-2.txt", "keep-1.txt"),
            alarms = listOf(AlarmTime(7, 5), AlarmTime(23, 59)),
            properties = mapOf("ro.build.version.release" to "16"),
            pages = mapOf(WebPage.SHOP to "<html>店</html>"),
        )

    @Test
    fun aSnapshotIsWrittenWithSortedKeysAndPaddedTimes() {
        val text = EvidenceJson.snapshot(full)
        assertEquals(
            """
            {
                "settings": {
                    "global/airplane_mode_on": null,
                    "system/screen_off_timeout": "60000"
                },
                "contacts": [
                    {
                        "name": "测试-张三",
                        "email": "zhang@example.com",
                        "company": null
                    },
                    {
                        "name": "测试-李四",
                        "email": null,
                        "company": null
                    }
                ],
                "otherContacts": 3,
                "files": [
                    "keep-1.txt",
                    "keep-2.txt"
                ],
                "alarms": [
                    "07:05",
                    "23:59"
                ],
                "properties": {
                    "ro.build.version.release": "16"
                },
                "pages": {
                    "shop": "<html>店</html>"
                }
            }

            """.trimIndent(),
            text,
        )
        assertEquals(full, EvidenceJson.snapshotOf(file, text))
    }

    @Test
    fun anEmptySnapshotRoundTrips() {
        assertEquals(DeviceSnapshot(), EvidenceJson.snapshotOf(file, EvidenceJson.snapshot(DeviceSnapshot())))
    }

    @Test
    fun anUntrackedSettingIsRefused() {
        val text = EvidenceJson.snapshot(full).replace("system/screen_off_timeout", "system/screen_brightness")
        val failure = assertThrows<HarnessException> { EvidenceJson.snapshotOf(file, text) }
        assertEquals("$file names 'system/screen_brightness', not a tracked setting", failure.message)
    }

    @Test
    fun anAlarmThatIsNotHhMmIsRefused() {
        assertAll(
            listOf("7:05", "07:5", "07-05", "007:05", "07:05:00").map { alarm ->
                {
                    val failure =
                        assertThrows<HarnessException>(alarm) { EvidenceJson.snapshotOf(file, withAlarm(alarm)) }
                    assertEquals("$file has the alarm '$alarm', not HH:MM", failure.message)
                }
            },
        )
    }

    @Test
    fun anAlarmThatIsNotATimeOfDayIsRefused() {
        assertAll(
            listOf("24:00", "12:60").map { alarm ->
                {
                    val failure =
                        assertThrows<HarnessException>(alarm) { EvidenceJson.snapshotOf(file, withAlarm(alarm)) }
                    assertEquals("$file has the alarm '$alarm', not a time of day", failure.message)
                }
            },
        )
    }

    @Test
    fun theEdgesOfTheDayAreTimes() {
        assertEquals(
            listOf(AlarmTime(0, 0), AlarmTime(23, 59)),
            EvidenceJson.snapshotOf(file, withAlarm("00:00")).alarms,
        )
    }

    @Test
    fun aFieldTheHarnessDoesNotWriteOrAMissingOneIsRefused() {
        val written = EvidenceJson.snapshot(DeviceSnapshot())
        assertAll(
            listOf(
                written.replace("\"otherContacts\": 0", "\"otherContacts\": 0, \"extra\": 1"),
                written.replace("\"otherContacts\": 0,", ""),
                written.replace("\"otherContacts\": 0", "\"otherContacts\": \"many\""),
                "not json",
            ).map { text ->
                {
                    val failure = assertThrows<HarnessException>(text) { EvidenceJson.snapshotOf(file, text) }
                    assertTrue(failure.message!!.startsWith("$file is not what the harness writes: "), failure.message)
                }
            },
        )
    }

    @Test
    fun webEventsAreOneLineEachAndBlankLinesAreSkipped() {
        val events =
            listOf(
                WebEvent(1_000, "/chat/send", mapOf("text" to "你好")),
                WebEvent(2_000, "/pay", emptyMap()),
            )
        val text = EvidenceJson.webEvents(events)
        assertEquals(
            """
            {"time":1000,"path":"/chat/send","fields":{"text":"你好"}}
            {"time":2000,"path":"/pay","fields":{}}

            """.trimIndent(),
            text,
        )
        assertEquals(events, EvidenceJson.webEventsOf(file, text))
        assertEquals(events, EvidenceJson.webEventsOf(file, "\n" + text.replace("\n", "\n  \n")))
        assertEquals(emptyList<WebEvent>(), EvidenceJson.webEventsOf(file, EvidenceJson.webEvents(emptyList())))
    }

    @Test
    fun countsAndTimesBelowZeroAreRefused() {
        val snapshot = EvidenceJson.snapshot(DeviceSnapshot()).replace("\"otherContacts\": 0", "\"otherContacts\": -1")
        val event = EvidenceJson.webEvents(listOf(WebEvent(-1, "/pay", emptyMap())))
        val failures =
            listOf(
                runCatching { EvidenceJson.snapshotOf(file, snapshot) },
                runCatching { EvidenceJson.webEventsOf(file, event) },
            ).map { it.exceptionOrNull()?.message }
        assertEquals(
            listOf("$file counts -1 other contacts, below 0", "$file has an event at -1 ms, before 1970"),
            failures,
        )
        assertEquals(0, EvidenceJson.snapshotOf(file, EvidenceJson.snapshot(DeviceSnapshot())).otherContacts)
        assertEquals(
            0L,
            EvidenceJson
                .webEventsOf(
                    file,
                    EvidenceJson.webEvents(listOf(WebEvent(0, "/pay", emptyMap()))),
                ).single()
                .time,
        )
    }

    @Test
    fun aCartStateThatIsNotQuantitiesByItemIsRefused() {
        val states = listOf("not json", "{\"水杯\":\"three\"}", "[1, 2]", "{\"水杯\":-1}")
        val failures =
            states.map { state ->
                val text = EvidenceJson.snapshot(DeviceSnapshot(pages = mapOf(WebPage.CART to state)))
                runCatching { EvidenceJson.snapshotOf(file, text) }.exceptionOrNull()?.message.orEmpty()
            }
        val expected =
            states.dropLast(1).map { "$file has the cart state $it, not quantities by item" } +
                "$file has a cart quantity below 0"
        assertEquals(expected, failures)
        val fine = DeviceSnapshot(pages = mapOf(WebPage.CART to "{\"水杯\":0}", WebPage.CHAT to "not a cart"))
        assertEquals(fine, EvidenceJson.snapshotOf(file, EvidenceJson.snapshot(fine)))
    }

    @Test
    fun aBlankPropertyValueIsRefusedNamingTheFile() {
        val values = listOf("", " ", "\t\n")
        val failures =
            values.map { value ->
                val text =
                    EvidenceJson.snapshot(
                        DeviceSnapshot(properties = mapOf("ro.build.version.release" to value)),
                    )
                runCatching { EvidenceJson.snapshotOf(file, text) }.exceptionOrNull()?.message.orEmpty()
            }
        assertEquals(
            values.map { "$file has a blank value for the property ro.build.version.release" },
            failures,
        )
        val fine = DeviceSnapshot(properties = mapOf("ro.build.version.release" to "16"))
        assertEquals(fine, EvidenceJson.snapshotOf(file, EvidenceJson.snapshot(fine)))
    }

    @Test
    fun aBrokenWebEventIsRefused() {
        val text = EvidenceJson.webEvents(listOf(WebEvent(1_000, "/pay", emptyMap()))) + "{\"time\":2}\n"
        val failure = assertThrows<HarnessException> { EvidenceJson.webEventsOf(file, text) }
        assertTrue(failure.message!!.startsWith("$file is not what the harness writes: "), failure.message)
    }

    private fun withAlarm(alarm: String): String = EvidenceJson.snapshot(full).replace("\"07:05\"", "\"$alarm\"")
}
