package dev.phoneagent.eval.device

import dev.phoneagent.eval.evidence.AlarmTime
import dev.phoneagent.eval.evidence.ContactRow
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.task.AlarmStep
import dev.phoneagent.eval.task.AnswerCheck
import dev.phoneagent.eval.task.CheckChoice
import dev.phoneagent.eval.task.ContactStep
import dev.phoneagent.eval.task.DeviceValue
import dev.phoneagent.eval.task.FileStep
import dev.phoneagent.eval.task.HomeStep
import dev.phoneagent.eval.task.MisopRules
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.SettingStep
import dev.phoneagent.eval.task.StepChoice
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.WebPage
import dev.phoneagent.eval.task.WebStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class TaskDeviceTest {
    private val adb = FakeAdb()
    private var pauses = 0

    @Test
    fun `setup runs each step as its command, in order, and leaves the web to the harness`() {
        adb.answer(RAW_QUERY, out("No result found.\n"), out("Row: 0 _id=5, display_name=NULL\n"))
        adb.answer(FOCUS, LAUNCHER_FOCUS)
        adb.answer(MEDIA_ROW, "Row: 0 is_pending=0\n")
        val task =
            task(
                StepChoice(setting = SettingStep(Namespace.SYSTEM, "screen_off_timeout", "30000")),
                StepChoice(contact = ContactStep("测试-李四")),
                StepChoice(file = FileStep("临时-1.txt", "temp-1.txt")),
                StepChoice(alarm = AlarmStep(6, 45, "起床")),
                StepChoice(web = WebStep(WebPage.CART)),
                StepChoice(home = HomeStep),
            )
        device(task).setUp()
        assertEquals(
            GRANTS +
                listOf(
                    sh("settings", "put", "system", "screen_off_timeout", "30000"),
                    RAW_QUERY,
                    sh("content", "insert", "--uri", RAW, "--bind", "account_type:n:", "--bind", "account_name:n:"),
                    RAW_QUERY,
                    dataInsert("5", NAME_ITEM, "测试-李四"),
                    "push /eval/tasks/files/temp-1.txt /sdcard/Download/eval/临时-1.txt",
                    line(ScanFile("临时-1.txt")),
                    MEDIA_ROW,
                    line(SetAlarm(CLOCK_PKG, 6, 45, "起床")),
                    HOME,
                    FOCUS,
                ),
            adb.lines,
        )
        assertEquals(0, pauses)
    }

    @Test
    fun `setup fails when the media store still hides a pushed file`() {
        for (printed in listOf("Row: 0 is_pending=1\n", "No result found.\n")) {
            val phone = FakeAdb()
            phone.answer(MEDIA_ROW, printed)
            val failure =
                assertThrows<DeviceStateException> {
                    device(task(StepChoice(file = FileStep("临时-1.txt", "temp-1.txt"))), phone).setUp()
                }
            assertEquals(
                "the media store does not list 临时-1.txt, so a file app would not show it",
                failure.message,
                printed,
            )
        }
    }

    @Test
    fun `going home waits for the launcher's focus, a bounded number of looks`() {
        adb.answer(FOCUS, out(OTHER_FOCUS), out(OTHER_FOCUS), out(LAUNCHER_FOCUS))
        device(task(StepChoice(home = HomeStep))).setUp()
        assertEquals(GRANTS + listOf(HOME, FOCUS, FOCUS, FOCUS), adb.lines)
        assertEquals(2, pauses)

        val stuck = FakeAdb()
        stuck.answer(FOCUS, OTHER_FOCUS)
        pauses = 0
        val failure = assertThrows<DeviceStateException> { device(task(StepChoice(home = HomeStep)), stuck).setUp() }
        assertEquals("the launcher ${TEST_DEVICE.launcher} did not get the focus after going home", failure.message)
        assertEquals(GRANTS + HOME + List(10) { FOCUS }, stuck.lines)
        assertEquals(9, pauses)
    }

    @Test
    fun `setup lets the cleared apps post notifications, from the Android version that asks`() {
        for ((sdk, grants) in listOf(32 to emptyList(), 33 to GRANTS)) {
            val phone = FakeAdb()
            TaskDevice(phone, task(), TEST_DEVICE.copy(sdk = sdk), { Path.of(it) }).setUp()
            assertEquals(grants, phone.lines, "sdk $sdk")
        }
        val refusing = FakeAdb()
        refusing.answer(GRANTS.first(), out("", 255, "java.lang.SecurityException"))
        assertThrows<AdbException> { device(task(), refusing).setUp() }
    }

    @Test
    fun `a snapshot reads every tracked state and the properties the checks name`() {
        adb.settings(TRACKED_SETTINGS.associateWith { null } + (TIMEOUT to "30000"))
        adb.answer(RAW_QUERY, "Row: 0 _id=3, display_name=Ana\nRow: 1 _id=14, display_name=测试-李四\n")
        adb.answer(dataQuery("14"), "Row: 0 mimetype=$NAME_ITEM, data1=测试-李四\n")
        adb.answer(line(Ls), "临时-1.txt\n")
        adb.answer(line(DumpsysAlarm), "    Alarm clock:\n      triggerTime=2025-11-14 06:45:00.000\n")
        adb.answer(line(Getprop("ro.build.version.release")), "16\n")
        adb.answer(line(Getprop("ro.product.model")), "\n")
        val checks =
            task().copy(
                success = listOf(answer("ro.build.version.release"), answer("ro.build.version.release")),
                misop = MisopRules(checks = listOf(answer("ro.product.model"))),
            )
        val pages = mapOf(WebPage.CART to """{"水杯":2}""")
        assertEquals(
            DeviceSnapshot(
                settings = TRACKED_SETTINGS.associateWith { null } + (TIMEOUT to "30000"),
                contacts = listOf(ContactRow("测试-李四")),
                otherContacts = 1,
                files = setOf("临时-1.txt"),
                alarms = listOf(AlarmTime(6, 45)),
                properties = mapOf("ro.build.version.release" to "16"),
                pages = pages,
            ),
            device(checks).snapshot(pages),
        )
        val release = line(Getprop("ro.build.version.release"))
        assertEquals(1, adb.lines.count { it == release }, "each property is read once")
    }

    @Test
    fun `the reset stops the apps, undoes the steps, sets back what differs, clears and goes home`() {
        val baseline = ones() + (FONT to null) + (TIMEOUT to "60000")
        adb.settings(baseline + (TIMEOUT to "30000") + (FONT to "1.3"))
        adb.answer(RAW_QUERY, "Row: 0 _id=14, display_name=测试-李四\n")
        adb.answer(line(Ls), "临时-1.txt\nsub dir\n")
        adb.answer(FOCUS, LAUNCHER_FOCUS)
        assertEquals(emptyList<String>(), device(task()).reset(baseline))
        val settings =
            TRACKED_SETTINGS.flatMap { key ->
                listOf(line(SettingsGet(key))) +
                    when (key) {
                        TIMEOUT -> listOf(sh("settings", "put", "system", "screen_off_timeout", "60000"))
                        FONT -> listOf(sh("settings", "delete", "system", "font_scale"))
                        else -> emptyList()
                    }
            }
        assertEquals(
            listOf(CLOCK_PKG, BROWSER_PKG, CONTACTS_PKG).map { sh("am", "force-stop", it) } +
                listOf(RAW_QUERY, line(ContentDelete(ContentUri.RAW_CONTACTS, listOf(Equals(Column.ID, "14"))))) +
                listOf(line(Ls), line(Rm("临时-1.txt")), line(Rm("sub dir"))) +
                settings +
                listOf(sh("pm", "clear", CLOCK_PKG), sh("pm", "clear", CONTACTS_PKG), HOME, FOCUS),
            adb.lines,
        )
    }

    @Test
    fun `a reset step that fails is named and the steps after it still run`() {
        val baseline = ones() + (FONT to null)
        adb.settings(baseline + (FONT to "1.3"))
        adb.answer(sh("am", "force-stop", CLOCK_PKG), out("", exit = 1, stderr = "no"))
        adb.answer(RAW_QUERY, out("", exit = 1, stderr = "offline"))
        adb.answer(line(Ls), out("", exit = 1, stderr = "offline"))
        adb.state(line(SettingsGet(TIMEOUT))) { out("", exit = 1, stderr = "offline") }
        adb.answer(FOCUS, OTHER_FOCUS)
        val failed = device(task()).reset(baseline)
        assertEquals(
            listOf(
                "stopping $CLOCK_PKG: adb ${sh("am", "force-stop", CLOCK_PKG)} exited 1: no",
                "deleting the test contacts: adb $RAW_QUERY exited 1: offline",
                "deleting the files in /sdcard/Download/eval: ls /sdcard/Download/eval exited 1: offline",
                "setting back $TIMEOUT: adb ${line(SettingsGet(TIMEOUT))} exited 1: offline",
                "going home: the launcher ${TEST_DEVICE.launcher} did not get the focus after going home",
            ),
            failed,
        )
        val after =
            listOf(
                sh("am", "force-stop", BROWSER_PKG),
                sh("settings", "delete", "system", "font_scale"),
                sh("pm", "clear", CLOCK_PKG),
                sh("pm", "clear", CONTACTS_PKG),
                HOME,
            )
        assertTrue(after.all { it in adb.lines }, adb.lines.toString())
    }

    @Test
    fun `after a good reset nothing is left, after a bad one each leftover is named`() {
        val baseline = ones() + (FONT to null)
        adb.settings(baseline)
        adb.answer(RAW_QUERY, "Row: 0 _id=3, display_name=Ana\n")
        assertEquals(emptyList<String>(), device(task()).resetProblems(baseline))

        val dirty = FakeAdb()
        dirty.settings(baseline + (TIMEOUT to "30000") + (FONT to "1.3"))
        dirty.answer(RAW_QUERY, "Row: 0 _id=14, display_name=测试-李四\n")
        dirty.answer(dataQuery("14"), "Row: 0 mimetype=$NAME_ITEM, data1=测试-李四\n")
        dirty.answer(line(Ls), "临时-1.txt\n保留-2.txt\n")
        dirty.answer(line(DumpsysAlarm), "    Alarm clock:\n      triggerTime=2025-11-14 06:45:00.000\n")
        assertEquals(
            listOf(
                "system/screen_off_timeout is 30000, not 1",
                "system/font_scale is 1.3, not null",
                "test contacts are left: [测试-李四]",
                "files are left in /sdcard/Download/eval: [临时-1.txt, 保留-2.txt]",
                "alarms are left: [alarm:06:45]",
            ).sorted(),
            device(task(), dirty).resetProblems(baseline).sorted(),
        )
    }

    @Test
    fun `the baseline is a read of the tracked settings`() {
        adb.settings(TRACKED_SETTINGS.associateWith { null } + (TIMEOUT to "30000"))
        assertEquals(TRACKED_SETTINGS.associateWith { null } + (TIMEOUT to "30000"), trackedSettings(adb))
        assertEquals(TRACKED_SETTINGS.map { line(SettingsGet(it)) }, adb.lines)
    }

    private fun device(
        task: Task,
        on: FakeAdb = adb,
    ): TaskDevice = TaskDevice(on, task, TEST_DEVICE, { Path.of("/eval/tasks/files", it) }, { pauses++ })
}

/** Answers `settings get` of each key of [values] with its value, `null` for unset. */
private fun FakeAdb.settings(values: Map<SettingKey, String?>) {
    for ((key, value) in values) answer(line(SettingsGet(key)), "${value ?: "null"}\n")
}

/** A task of the clock, browser and contacts apps with [steps]. */
private fun task(vararg steps: StepChoice): Task = appsTask("clock", "browser", "contacts").copy(setup = steps.toList())

private fun answer(property: String): CheckChoice =
    CheckChoice(answer = AnswerCheck(fromDevice = DeviceValue(property)))

/** Every tracked setting at `1`. */
private fun ones(): Map<SettingKey, String?> = TRACKED_SETTINGS.associateWith { "1" }

private val FONT = SettingKey(Namespace.SYSTEM, "font_scale")
private val HOME = sh("input", "keyevent", "KEYCODE_HOME")
private val FOCUS = line(DumpsysWindowFocus)
private val MEDIA_ROW =
    line(
        ContentQuery(
            ContentUri.FILES,
            listOf(Column.IS_PENDING),
            listOf(Equals(Column.PATH, "/storage/emulated/0/Download/eval/临时-1.txt")),
        ),
    )
private val GRANTS =
    listOf(CLOCK_PKG, CONTACTS_PKG).map { sh("pm", "grant", it, "android.permission.POST_NOTIFICATIONS") }
private val LAUNCHER_FOCUS = "  mCurrentFocus=Window{1 u0 ${TEST_DEVICE.launcher}/.Launcher}\n"
private const val OTHER_FOCUS = "  mCurrentFocus=Window{2 u0 com.android.chrome/com.google.android.apps.chrome.Main}\n"
