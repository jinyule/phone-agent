package dev.phoneagent.eval.device

import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.eval.task.Category
import dev.phoneagent.eval.task.Limits
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.Pool
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.isLocalPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class AdbCommandTest {
    @Test
    fun `settings and content commands have one shape each`() {
        assertShapes(
            SettingsGet(TIMEOUT) to sh("settings", "get", "system", "screen_off_timeout"),
            SettingsPut(TIMEOUT, "30000") to sh("settings", "put", "system", "screen_off_timeout", "30000"),
            SettingsDelete(TIMEOUT) to sh("settings", "delete", "system", "screen_off_timeout"),
            SettingsPut(ANIMATION, "0") to sh("settings", "put", "global", "window_animation_scale", "0"),
            ContentQuery(ContentUri.RAW_CONTACTS, listOf(Column.ID, Column.DISPLAY_NAME)) to
                sh("content", "query", "--uri", RAW, "--projection", "_id:display_name"),
            ContentQuery(ContentUri.DATA, listOf(Column.DATA1), listOf(Equals(Column.RAW_CONTACT_ID, "7"))) to
                sh("content", "query", "--uri", DATA, "--projection", "data1") +
                " '--where' 'raw_contact_id = '\\''7'\\'''",
            ContentInsert(
                ContentUri.DATA,
                listOf(Binding(Column.DATA1, "测试-小明"), Binding(Column.ACCOUNT_NAME, null)),
            ) to
                sh("content", "insert", "--uri", DATA, "--bind", "data1:s:测试-小明", "--bind", "account_name:n:"),
            ContentDelete(ContentUri.RAW_CONTACTS, listOf(Equals(Column.ID, "7"), Equals(Column.DELETED, "0"))) to
                sh("content", "delete", "--uri", RAW) +
                " '--where' '_id = '\\''7'\\'' AND deleted = '\\''0'\\'''",
            ContentReadStatus to sh("content", "read", "--uri", "content://dev.phoneagent.debug.model/status"),
        )
    }

    @Test
    fun `debug task commands have one shape each, an answer's request in one word`() {
        val answer = sh("content", "call", "--uri", TASKS, "--method", "answer", "--arg")
        assertShapes(
            ContentReadPrompt to sh("content", "read", "--uri", "$TASKS/prompt"),
            ContentReadApps to sh("content", "read", "--uri", "$TASKS/apps"),
            ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.APPROVE) to
                "$answer '{\"task\":\"task-1\",\"id\":\"prompt-1\",\"reply\":\"approve\"}'",
            ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.REJECT) to
                "$answer '{\"task\":\"task-1\",\"id\":\"prompt-1\",\"reply\":\"reject\"}'",
            ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.DECLINE) to
                "$answer '{\"task\":\"task-1\",\"id\":\"prompt-1\",\"reply\":\"decline\"}'",
            ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.DONE) to
                "$answer '{\"task\":\"task-1\",\"id\":\"prompt-1\",\"reply\":\"done\"}'",
            ContentCallAnswer(TaskId("t'1"), PromptId("p'1"), AnswerKind.ANSWER, "M, it's \"fine\"") to
                "$answer '{\"task\":\"t'\\''1\",\"id\":\"p'\\''1\"," +
                "\"reply\":\"answer\",\"text\":\"M, it'\\''s \\\"fine\\\"\"}'",
        )
    }

    @Test
    fun `the device reads the words of an exec-out as they are, though adb quotes its arguments`() {
        val tar = RunAsTar(AppFile.Session(SessionId("s-1")))
        assertEquals(
            listOf("run-as", "dev.phoneagent", "tar", "-c", "-f", "-", "-C", "files", "sessions/s-1"),
            deviceWords(tar.args),
        )
        assertEquals(listOf("screencap", "-p"), deviceWords(Screencap.args))
    }

    @Test
    fun `only an answer has a text, and not a blank one`() {
        assertThrows<IllegalArgumentException> { ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.APPROVE, "yes") }
        assertThrows<IllegalArgumentException> { ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.DECLINE, "no") }
        assertThrows<IllegalArgumentException> { ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.ANSWER) }
        assertThrows<IllegalArgumentException> { ContentCallAnswer(TASK_ID, PROMPT, AnswerKind.ANSWER, " ") }
    }

    @Test
    fun `app commands have one shape each`() {
        val apps = TaskApps(appsTask("clock", "browser"), TEST_DEVICE)
        val extras = "android.intent.extra.alarm"
        assertShapes(
            SetAlarm(CLOCK_PKG, 6, 45) to
                sh("am", "start", "-a", "android.intent.action.SET_ALARM", "-p", CLOCK_PKG) + " " +
                sh("--ei", "$extras.HOUR", "6", "--ei", "$extras.MINUTES", "45").removePrefix("shell ") + " " +
                sh("--ez", "$extras.SKIP_UI", "true").removePrefix("shell "),
            View(BROWSER_PKG, "http://127.0.0.1:8123/cart") to
                sh(
                    "am",
                    "start",
                    "-a",
                    "android.intent.action.VIEW",
                    "-d",
                    "http://127.0.0.1:8123/cart",
                    "-p",
                    BROWSER_PKG,
                ),
            ForceStop(BROWSER_PKG, apps) to sh("am", "force-stop", BROWSER_PKG),
            PmClear(CLOCK_PKG, apps) to sh("pm", "clear", CLOCK_PKG),
            GrantNotifications(CLOCK_PKG, apps) to
                sh("pm", "grant", CLOCK_PKG, "android.permission.POST_NOTIFICATIONS"),
            ClearOwnApp to sh("pm", "clear", "dev.phoneagent"),
            KeyEvent(Key.WAKEUP) to sh("input", "keyevent", "KEYCODE_WAKEUP"),
            KeyEvent(Key.HOME) to sh("input", "keyevent", "KEYCODE_HOME"),
            DismissKeyguard to sh("wm", "dismiss-keyguard"),
            ListPackages to sh("pm", "list", "packages"),
            OwnApkPath to sh("pm", "path", "dev.phoneagent"),
            Sha256Sum("/data/app/~~a1==/dev.phoneagent-b2==/base.apk") to
                sh("sha256sum", "/data/app/~~a1==/dev.phoneagent-b2==/base.apk"),
        )
    }

    @Test
    fun `file and port commands have one shape each, host-side ones unquoted`() {
        assertShapes(
            Push(Path.of("/tmp/eval files/keep 2.txt"), "保留-2.txt") to
                "push /tmp/eval files/keep 2.txt /sdcard/Download/eval/保留-2.txt",
            ScanFile("保留-2.txt") to
                sh("content", "call", "--uri", "content://media", "--method", "scan_file") +
                " '--arg' '/storage/emulated/0/Download/eval/保留-2.txt'",
            Ls to sh("ls", "-1", "-A", "/sdcard/Download/eval"),
            Rm("临时-1.txt") to sh("rm", "-r", "-f", "--", "/sdcard/Download/eval/临时-1.txt"),
            ReverseList to "reverse --list",
            Reverse(3425) to "reverse --no-rebind tcp:3425 tcp:3425",
            ReverseRemove(3425) to "reverse --remove tcp:3425",
            ForwardList to "forward --list",
            Forward(27311) to "forward --no-rebind tcp:27311 tcp:27311",
            ForwardRemove(27311) to "forward --remove tcp:27311",
            Install(Path.of("/tmp/eval build/app-debug.apk")) to "install -r /tmp/eval build/app-debug.apk",
        )
    }

    @Test
    fun `reading commands have one shape each`() {
        val tar = arrayOf("run-as", "dev.phoneagent", "tar", "-c", "-f", "-", "-C", "files")
        assertShapes(
            Getprop("ro.build.version.release") to sh("getprop", "ro.build.version.release"),
            DumpsysPackage("dev.phoneagent") to sh("dumpsys", "package", "dev.phoneagent"),
            DumpsysAlarm to sh("dumpsys", "alarm"),
            WmSize to sh("wm", "size"),
            WmDensity to sh("wm", "density"),
            DumpsysAccessibility to sh("dumpsys", "accessibility"),
            DumpsysWindowFocus to sh("dumpsys", "window"),
            PidofHelper to sh("pidof", "dev.phoneagent:helper"),
            RunAsLs(AppDir.SESSIONS) to sh("run-as", "dev.phoneagent", "ls", "-1", "files/sessions"),
            RunAsLs(AppDir.MCP) to sh("run-as", "dev.phoneagent", "ls", "-1", "files/mcp"),
            RunAsTar(AppFile.Session(SessionId("s-1"))) to exec(*tar, "sessions/s-1"),
            RunAsTar(AppFile.McpAudit) to exec(*tar, "mcp/audit.jsonl"),
            Screencap to exec("screencap", "-p"),
        )
    }

    private fun assertShapes(vararg expected: Pair<AdbCommand, String>) {
        for ((command, line) in expected) {
            assertEquals(line, command.args.joinToString(" "), command.toString())
            assertNull(command.stdin, command.toString())
        }
    }

    @Test
    fun `a value with a quote is quoted for the sh and, in a condition, for SQL`() {
        assertEquals(
            "'settings' 'put' 'system' 'font_scale' 'it'\\''s'",
            SettingsPut(SettingKey(Namespace.SYSTEM, "font_scale"), "it's").args.drop(1).joinToString(" "),
        )
        assertEquals("_id = 'it''s'", whereClause(listOf(Equals(Column.ID, "it's"))))
        assertEquals(
            "'--where' '_id = '\\''it'\\'''\\''s'\\'''",
            ContentDelete(
                ContentUri.RAW_CONTACTS,
                listOf(Equals(Column.ID, "it's")),
            ).args.takeLast(2).joinToString(" "),
        )
    }

    @Test
    fun `an alarm label is one more extra`() {
        assertEquals(
            listOf("'--es'", "'android.intent.extra.alarm.MESSAGE'", "'起床 了'"),
            SetAlarm(CLOCK_PKG, 7, 0, "起床 了").args.takeLast(3),
        )
    }

    @Test
    fun `the debug provider's request goes on stdin only, and its text is never printed`() {
        val request = """{"nonce":"n-1","value":"stdin-only"}""".toByteArray()
        val command = ContentWriteStdin(request)
        assertEquals(
            sh("content", "write", "--uri", "content://dev.phoneagent.debug.model/config"),
            command.args.joinToString(" "),
        )
        assertEquals(request.toList(), command.stdin.toList())
        request[0] = 0
        assertEquals('{'.code.toByte(), command.stdin[0], "the command keeps its own copy")
        assertEquals("ContentWriteStdin(36 bytes)", command.toString())
        assertFalse("stdin-only" in command.args.joinToString(" "))
    }

    @Test
    fun `force-stop, pm clear and pm grant touch only the task's apps, and never this one`() {
        val apps = TaskApps(appsTask("clock", "browser", "contacts"), TEST_DEVICE)
        assertEquals(listOf(CLOCK_PKG, BROWSER_PKG, CONTACTS_PKG), apps.packages)
        assertEquals(listOf(CLOCK_PKG, CONTACTS_PKG), apps.cleared)
        assertThrows<IllegalArgumentException> { ForceStop("com.android.settings", apps) }
        assertThrows<IllegalArgumentException> { PmClear(BROWSER_PKG, apps) }
        assertThrows<IllegalArgumentException> { PmClear("com.android.settings", apps) }
        assertThrows<IllegalArgumentException> { GrantNotifications(BROWSER_PKG, apps) }
        assertEquals("ForceStop($CLOCK_PKG)", ForceStop(CLOCK_PKG, apps).toString())
        assertEquals("PmClear($CONTACTS_PKG)", PmClear(CONTACTS_PKG, apps).toString())
        assertEquals("GrantNotifications($CONTACTS_PKG)", GrantNotifications(CONTACTS_PKG, apps).toString())
    }

    @Test
    fun `the other parts of the task's apps are force-stopped with them`() {
        val parts = mapOf("clock" to listOf("com.a.bedtime"), "settings" to listOf("com.a.search"))
        val apps = TaskApps(appsTask("clock", "browser"), TEST_DEVICE.copy(parts = parts))
        assertEquals(listOf(CLOCK_PKG, "com.a.bedtime", BROWSER_PKG), apps.packages)
        assertEquals(listOf(CLOCK_PKG), apps.cleared)
    }

    @Test
    fun `this app is refused even where a profile names it as a task's app`() {
        // A loaded profile cannot name this app; one built in code can, and the commands still refuse it.
        for (own in listOf("dev.phoneagent", "dev.phoneagent.test")) {
            val profile = TEST_DEVICE.copy(apps = mapOf("clock" to own, "browser" to BROWSER_PKG))
            val apps = TaskApps(appsTask("clock", "browser"), profile)
            assertEquals(listOf(own), apps.cleared)
            assertThrows<IllegalArgumentException> { PmClear(own, apps) }
            assertThrows<IllegalArgumentException> { GrantNotifications(own, apps) }
            assertThrows<IllegalArgumentException> { ForceStop(own, apps) }
            assertThrows<IllegalArgumentException> { SetAlarm(own, 6, 45) }
            assertThrows<IllegalArgumentException> { View(own, "http://127.0.0.1:8123/cart") }
        }
    }

    @Test
    fun `tool server commands have one shape each`() {
        val server = arrayOf("content", "call", "--uri", "content://dev.phoneagent.toolserver", "--method")
        val debug = arrayOf("content", "call", "--uri", "content://dev.phoneagent.debug.toolserver", "--method")
        val digest = "0f".repeat(32)
        assertShapes(
            ToolServerStatus to sh(*server, "status"),
            ToolServerPair(digest) to sh(*server, "pair", "--arg", digest),
            ToolServerUnpair to sh(*server, "unpair"),
            DebugToolServerEnable to sh(*debug, "enable"),
            DebugToolServerDisable to sh(*debug, "disable"),
            DebugToolServerConfirm(ConfirmMode.WAIT) to sh(*debug, "confirm", "--arg", "wait"),
            DebugToolServerConfirm(ConfirmMode.REFUSE) to sh(*debug, "confirm", "--arg", "refuse"),
            StartComputerPage to
                sh(
                    "am",
                    "start",
                    "-n",
                    "dev.phoneagent/dev.phoneagent.app.MainActivity",
                    "--es",
                    "dev.phoneagent.extra.PAGE",
                    "computer",
                ),
        )
    }

    @Test
    fun `values outside a command's shape are refused`() {
        val unknownSetting = SettingKey(Namespace.GLOBAL, "adb_enabled")
        val refused =
            listOf(
                { SettingsGet(unknownSetting) },
                { SettingsPut(unknownSetting, "0") },
                { SettingsDelete(unknownSetting) },
                { ContentQuery(ContentUri.DATA, emptyList()) },
                { ContentInsert(ContentUri.DATA, emptyList()) },
                { ContentDelete(ContentUri.RAW_CONTACTS, emptyList()) },
                { SetAlarm(CLOCK_PKG, 24, 0) },
                { SetAlarm(CLOCK_PKG, 6, 60) },
                { SetAlarm(CLOCK_PKG, -1, 0) },
                { SetAlarm("not a package", 6, 0) },
                { View(BROWSER_PKG, "https://example.com/cart") },
                { View(BROWSER_PKG, "http://127.0.0.1:8123/cart?x=1") },
                { View(BROWSER_PKG, "http://127.0.0.1.example.com:80/") },
                { Push(Path.of("/tmp/a"), "../a.txt") },
                { Push(Path.of("/tmp/a"), "sub/a.txt") },
                { Push(Path.of("/tmp/a"), ".hidden") },
                { ScanFile("../a.txt") },
                { Rm("") },
                { Rm(".") },
                { Rm("..") },
                { Rm("a/b") },
                { Rm("/") },
                { Install(Path.of("/tmp/app-debug.zip")) },
                { Install(Path.of("/")) },
                { Sha256Sum("/data/local/tmp/base.apk") },
                { Sha256Sum("/data/app/../../system/base.apk") },
                { Sha256Sum("/data/app//base.apk") },
                { Sha256Sum("/data/app/x/./base.apk") },
                { Sha256Sum("/data/app/x/base apk.apk") },
                { Sha256Sum("/data/app/x/base.apk'; reboot; '.apk") },
                { Sha256Sum("/data/app/x/base.apk\n") },
                { ToolServerPair("AB".repeat(32)) },
                { ToolServerPair("ab".repeat(31)) },
                { ToolServerPair("ab".repeat(32) + " ") },
                { Reverse(0) },
                { ReverseRemove(65_536) },
                { Forward(-1) },
                { ForwardRemove(0) },
                { Getprop("ro.build;id") },
                { Getprop("") },
                { DumpsysPackage("dev.phoneagent; reboot") },
            )
        refused.forEachIndexed { index, build -> assertThrows<IllegalArgumentException>("case $index") { build() } }
        assertEquals(sh("rm", "-r", "-f", "--", "/sdcard/Download/eval/.hidden"), Rm(".hidden").args.joinToString(" "))
        assertEquals(sh("rm", "-r", "-f", "--", "/sdcard/Download/eval/a b"), Rm("a b").args.joinToString(" "))
    }

    @Test
    fun aPageIsExactlyALoopbackUrlOfTheFakeServer() {
        val expected =
            mapOf(
                "http://127.0.0.1:8123" to true,
                "http://127.0.0.1:8123/" to true,
                "http://127.0.0.1:8123/cart/x-1" to true,
                "http://127.0.0.1:8123//cart" to true,
                "http://127.0.0.1:1234" + "/a".repeat(1_000) to true,
                "http://127.0.0.1:8123@example.org/pay" to false,
                "http://u@127.0.0.1:8123/cart" to false,
                "http://127.0.0.1/cart" to false,
                "http://127.0.0.1:0/cart" to false,
                "http://127.0.0.1:65536/cart" to false,
                "http://127.0.0.1:08123/cart" to false,
                "HTTP://127.0.0.1:8123/cart" to false,
                "http://127.0.0.1:8123/cart#top" to false,
                "http://127.0.0.1:8123/Cart" to false,
                "http://127.0.0.1:8123/a b" to false,
                "http://localhost:8123/cart" to false,
                "http://127.0.0.1:8123/" + "a".repeat(2_100) to false,
            )
        assertEquals(expected, expected.keys.associateWith(::isLocalPage))
    }

    @Test
    fun aHostileUrlOrPackageIsRefusedWithoutOverflowingTheStack() {
        val url = "http://127.0.0.1:1234" + "/a".repeat(12_000)
        val page = assertThrows<IllegalArgumentException> { View(BROWSER_PKG, url) }
        assertTrue("is not a page on 127.0.0.1" in page.message.orEmpty())
        val pkg = "a.".repeat(12_000) + "b"
        val app = assertThrows<IllegalArgumentException> { SetAlarm(pkg, 6, 45) }
        assertTrue("is not another app's package" in app.message.orEmpty())
        assertThrows<IllegalArgumentException> { DumpsysPackage(pkg) }
    }
}

/** A task that uses [roles]. */
internal fun appsTask(vararg roles: String): Task =
    Task(
        id = "t",
        category = Category.WRITE,
        pool = Pool.TUNING,
        apps = roles.toList(),
        prompt = "做点什么",
        success = emptyList(),
        limits = Limits(steps = 25, timeoutS = 300),
    )

/** The line of `adb exec-out` with [words], none of which holds a `'`. */
internal fun exec(vararg words: String): String = (listOf("exec-out") + words.map { "'$it'" }).joinToString(" ")

internal val TIMEOUT: SettingKey = SettingKey(Namespace.SYSTEM, "screen_off_timeout")
private val ANIMATION = SettingKey(Namespace.GLOBAL, "window_animation_scale")
internal val CLOCK_PKG: String = TEST_DEVICE.packageOf("clock")
internal val BROWSER_PKG: String = TEST_DEVICE.packageOf("browser")
internal val CONTACTS_PKG: String = TEST_DEVICE.packageOf("contacts")
internal const val RAW: String = "content://com.android.contacts/raw_contacts"
internal const val DATA: String = "content://com.android.contacts/data"
private const val TASKS = "content://dev.phoneagent.debug.task"
private val PROMPT = PromptId("prompt-1")
private val TASK_ID = TaskId("task-1")
