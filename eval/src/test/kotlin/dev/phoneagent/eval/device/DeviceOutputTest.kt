package dev.phoneagent.eval.device

import dev.phoneagent.eval.evidence.AlarmTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DeviceOutputTest {
    @Test
    fun `settings get prints null for an unset setting`() {
        assertEquals("30000", settingValue("30000\n"))
        assertEquals("30000", settingValue("30000\r\n"))
        assertEquals("", settingValue("\n"))
        assertNull(settingValue("null\n"))
        assertEquals("null-ish", settingValue("null-ish\n"))
    }

    @Test
    fun `getprop prints an empty line for an unset property`() {
        assertEquals("16", propertyValue("16\n"))
        assertNull(propertyValue("\n"))
        assertNull(propertyValue(""))
        assertNull(propertyValue(" \t\n"))
    }

    @Test
    fun `content rows are read column by column, NULL as null`() {
        val printed =
            """
            Row: 0 _id=1, display_name=Ana, Lee
            Row: 1 _id=12, display_name=NULL
            Row: 2 _id=13, display_name=测试-李四

            """.trimIndent()
        assertEquals(
            listOf(
                mapOf(Column.ID to "1", Column.DISPLAY_NAME to "Ana, Lee"),
                mapOf(Column.ID to "12", Column.DISPLAY_NAME to null),
                mapOf(Column.ID to "13", Column.DISPLAY_NAME to "测试-李四"),
            ),
            contentRows(printed, listOf(Column.ID, Column.DISPLAY_NAME)),
        )
        assertEquals(emptyList<Map<Column, String?>>(), contentRows("No result found.\n", listOf(Column.ID)))
    }

    @Test
    fun `a line that starts no row continues the last value`() {
        assertEquals(
            listOf(mapOf(Column.MIMETYPE to "vnd.android.cursor.item/note", Column.DATA1 to "two\nlines")),
            contentRows(
                "Row: 0 mimetype=vnd.android.cursor.item/note, data1=two\nlines\n",
                listOf(Column.MIMETYPE, Column.DATA1),
            ),
        )
    }

    @Test
    fun `rows of another shape are refused`() {
        val projection = listOf(Column.ID, Column.DISPLAY_NAME)
        assertThrows<AdbException> { contentRows("Error while accessing provider:contacts\n", projection) }
        assertThrows<AdbException> { contentRows("Row: 0 display_name=x, _id=1\n", projection) }
        assertThrows<AdbException> { contentRows("Row: 0 _id=1\n", projection) }
        assertThrows<AdbException> { contentRows("Row: 0 _id=1; display_name=x\n", projection) }
    }

    @Test
    fun `an answer's outcome is read from the bundle content call prints`() {
        assertEquals(
            listOf(AnswerOutcome.ANSWERED, AnswerOutcome.CLOSED, AnswerOutcome.BROKEN),
            listOf("answered", "closed", "broken").map { answerOutcome("Result: Bundle[{outcome=$it}]\n") },
        )
        for (output in listOf(
            "Result: Bundle[{outcome=maybe}]\n",
            "Result: Bundle[{outcome=answered, at=1}]\n",
            "Result: Bundle[{outcome=answered}]\nResult: Bundle[{outcome=answered}]\n",
            "Result: null\n",
            "",
        )) {
            val failure = assertThrows<AdbException>(output) { answerOutcome(output) }
            assertEquals("content call of answer printed no outcome the harness knows", failure.message)
        }
    }

    @Test
    fun `ls lists the names, none when the directory is not there yet`() {
        assertEquals(setOf("临时-1.txt", "保留-2.txt", ".hidden"), fileNames(out("临时-1.txt\n保留-2.txt\n.hidden\n")))
        assertEquals(emptySet<String>(), fileNames(out("")))
        assertEquals(
            emptySet<String>(),
            fileNames(out("", exit = 1, stderr = "ls: /sdcard/Download/eval: No such file or directory\n")),
        )
        val denied =
            assertThrows<AdbException> {
                fileNames(out("", exit = 1, stderr = "ls: /sdcard/Download/eval: Permission denied\nmore\n"))
            }
        assertEquals("ls /sdcard/Download/eval exited 1: ls: /sdcard/Download/eval: Permission denied", denied.message)
    }

    @Test
    fun `alarm clocks are read from their trigger times`() {
        val dump =
            """
            Current Alarm Manager state:
              Pending alarm batches: 2
                RTC_WAKEUP #0: Alarm{a1 type 0 origWhen 1763102700000 window 0 com.google.android.deskclock}
                  tag=*walarm*:com.android.deskclock.ALARM_ALERT
                  type=RTC_WAKEUP origWhen=2025-11-14 06:45:00.000 window=0 repeatInterval=0 count=0 flags=0x3
                  Alarm clock:
                    triggerTime=2025-11-14 06:45:00.000
                    showIntent=PendingIntent{b2: PendingIntentRecord{c3 com.google.android.deskclock startActivity}}
                ELAPSED #1: Alarm{d4 type 3 origWhen 99 window 0 android}
                  tag=*alarm*:android.intent.action.TIME_TICK
                RTC_WAKEUP #2: Alarm{e5 type 0 origWhen 1763190000000 window 0 com.google.android.deskclock}
                  Alarm clock:
                    triggerTime=2025-11-15 07:00:00.000
              Next alarm clock information:
                user:0 pendingSend:false time:1763102700000 = 2025-11-14 06:45:00 = +5h0m0s0ms
            """.trimIndent()
        assertEquals(listOf(AlarmTime(6, 45), AlarmTime(7, 0)), alarmTimes(dump))
        assertEquals(emptyList<AlarmTime>(), alarmTimes("Current Alarm Manager state:\n"))
    }

    @Test
    fun `an alarm clock the dump lists twice, pending and as the next wake from idle, is one alarm`() {
        val first = alarmDump("761c958", "2026-12-26 06:45:00.000")
        val pending = "  46 pending alarms:\n    RTC_WAKEUP #25: $first"
        val dump = "$pending\n  Next wake from idle: $first\n"
        assertEquals(listOf(AlarmTime(6, 45)), alarmTimes(dump))
        val second = alarmDump("5b1c0de", "2026-12-26 06:45:00.000")
        assertEquals(
            listOf(AlarmTime(6, 45), AlarmTime(6, 45)),
            alarmTimes("$pending\n    RTC_WAKEUP #26: $second\n  Next wake from idle: $first\n"),
            "two alarms of the same time are two",
        )
    }

    /** One alarm clock as API 36's `dumpsys alarm` writes it, cut to the lines around its time. */
    private fun alarmDump(
        id: String,
        time: String,
    ): String =
        """
        Alarm{$id type 0 origWhen 1798238700000 whenElapsed 53756546 com.google.android.deskclock}
              tag=*walarm*:com.android.deskclock.action.UPDATE_ALARM_INSTANCES
              type=RTC_WAKEUP origWhen=$time window=0 exactAllowReason=policy_permission repeatInterval=0 count=0
              Alarm clock:
                triggerTime=$time
                showIntent=PendingIntent{20bbab1: PendingIntentRecord{7c69b96 com.google.android.deskclock startActivity}}
        """.trimIndent()

    @Test
    fun `the focus is the package of mCurrentFocus`() {
        val dump =
            """
            WINDOW MANAGER WINDOWS (dumpsys window windows)
              mCurrentFocus=Window{8f3a2b1 u0 com.google.android.apps.nexuslauncher/com.google.android.Launcher}
              mFocusedApp=ActivityRecord{1 u0 com.google.android.apps.nexuslauncher/.NexusLauncherActivity t2}
            """.trimIndent()
        assertEquals("com.google.android.apps.nexuslauncher", focusedPackage(dump))
        assertEquals("NotificationShade", focusedPackage("  mCurrentFocus=Window{1c u0 NotificationShade}\n"))
        assertNull(focusedPackage("  mCurrentFocus=null\n"))
    }

    @Test
    fun `the ports a list of reverses or forwards maps are each line's second word, when it is a tcp port`() {
        val listed =
            "UsbFfs tcp:3425 tcp:3425\nemulator-5554\ttcp:47311 tcp:47311\n" +
                "emulator-5554 localabstract:x tcp:1\nemulator-5554 tcp:x tcp:2\nlonely\n\nemulator-5554 5000 tcp:5000\n"
        assertEquals(setOf(3425, 47311), mappedPorts(listed))
        assertEquals(emptySet<Int>(), mappedPorts(""))
    }

    @Test
    fun `a content call's bundle is read by its keys, and nothing else is`() {
        assertEquals(
            mapOf("result" to "ok", "needs_ui" to "true", "port" to "27311"),
            bundleValues("Result: Bundle[{result=ok, needs_ui=true, port=27311}]\n", "enable"),
        )
        assertEquals(emptyMap<String, String>(), bundleValues("Result: Bundle[{}]\n", "enable"))
        val refused =
            listOf(
                "Result: null\n",
                "Error: no provider\n",
                "Result: Bundle[{result=ok,needs_ui=true}]\n",
                "Result: Bundle[{Result=ok}]\n",
                "Result: Bundle[{result=}]\n",
                "Result: Bundle[{result=ok now}]\n",
                "Result: Bundle[{result=ok, result=storage}]\n",
                "Result: Bundle[{result=ok}]\nResult: Bundle[{result=ok}]\n",
            )
        for (output in refused) {
            val failure = assertThrows<AdbException>(output) { bundleValues(output, "enable") }
            assertTrue(failure.message.orEmpty().startsWith("content call of enable printed "), failure.message)
        }
    }

    @Test
    fun `the installed packages are read from their package lines, and any other line is refused`() {
        val list = "package:com.android.chrome\npackage:dev.phoneagent\n\n"
        assertEquals(setOf("com.android.chrome", "dev.phoneagent"), installedPackages(list))
        assertEquals(emptySet<String>(), installedPackages(""))
        assertThrows<AdbException> { installedPackages("package:com.android.chrome\nError: cannot list\n") }
    }

    @Test
    fun `the display's size and density are the override's when one is set`() {
        assertEquals(1080 to 2400, displaySize("Physical size: 1080x2400\n"))
        assertEquals(720 to 1600, displaySize("Physical size: 1080x2400\r\nOverride size: 720x1600\r\n"))
        assertEquals(420, displayDensity("Physical density: 420\n"))
        assertEquals(320, displayDensity("Physical density: 420\nOverride density: 320\n"))
        for (output in listOf("", "Physical size: wide\n", "size: 1x1\n")) {
            assertEquals("wm size printed no size", assertThrows<AdbException> { displaySize(output) }.message)
        }
        val none = assertThrows<AdbException> { displayDensity("Physical size: 1080x2400\n") }
        assertEquals("wm density printed no density", none.message)
    }

    @Test
    fun `a package's version is the installed one's, not that of the system image it replaced`() {
        val pkg = "com.android.chrome"
        val dump =
            "Packages:\n    versionCode=69 minSdk=29\n    versionName=133.0.1 beta\n" +
                "Hidden system packages:\n    versionName=91.0\n"
        assertEquals("133.0.1 beta", packageVersion(dump, pkg))
        val none = assertThrows<AdbException> { packageVersion("Unable to find package: $pkg\n", pkg) }
        assertEquals("dumpsys package $pkg printed no versionName", none.message)
    }

    @Test
    fun `the service is bound or crashed as those lines name it, by its label or its class name`() {
        val service = "dev.phoneagent/dev.phoneagent.app.service.AgentAccessibilityService"

        fun dump(
            bound: String,
            crashed: String,
        ) = "User state[\n     Bound services:{$bound}\n     Enabled services:{{$service}}\n" +
            "     Crashed services:{$crashed}\n"
        assertEquals(ServiceState(bound = false, crashed = false), serviceState(dump("", "")))
        assertEquals(
            ServiceState(bound = true, crashed = false),
            serviceState(dump("Service[label=PhoneAgent screen control]", "")),
        )
        assertEquals(ServiceState(bound = true, crashed = false), serviceState(dump("Service[label=$service]", "")))
        assertEquals(ServiceState(bound = false, crashed = true), serviceState(dump("", "{$service}")))
        assertEquals(
            ServiceState(bound = false, crashed = false),
            serviceState(dump("Service[label=Reader]", "{com.example/.Reader}")),
        )
        assertThrows<AdbException> { serviceState("     Bound services:{}\n") }
        assertThrows<AdbException> { serviceState("     Crashed services:{}\n") }
    }
}
