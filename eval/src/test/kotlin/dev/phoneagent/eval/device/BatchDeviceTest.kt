package dev.phoneagent.eval.device

import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.wire
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

/** A batch's device: checked before any change, prepared, checked before each task, put back after. */
class BatchDeviceTest {
    private val adb = FakeAdb()
    private var pauses = 0
    private val device = BatchDevice(adb, TEST_DEVICE) { pauses++ }

    @Test
    fun `a device without a profile's package, with another SDK, or with the service crashed is refused unchanged`() {
        val packages = (TEST_DEVICE.apps.values + TEST_DEVICE.launcher).joinToString("") { "package:$it\n" }
        val withoutChrome = packages.replace("package:com.android.chrome\n", "")
        val cases =
            listOf(
                Triple(withoutChrome, "36\n", UNBOUND) to "lacks the packages [com.android.chrome]",
                Triple(packages, "35\n", UNBOUND) to "SDK is 35, not 36",
                Triple(packages, "36\n", CRASHED) to "listed as crashed",
            )
        for ((outputs, problem) in cases) {
            val fake = FakeAdb()
            fake.answer(line(ListPackages), outputs.first)
            fake.answer(line(Getprop("ro.build.version.sdk")), outputs.second)
            fake.answer(A11Y, outputs.third)
            val failure = assertThrows<DeviceStateException>(problem) { BatchDevice(fake, TEST_DEVICE).checkProfile() }
            assertTrue(problem in failure.message.orEmpty(), failure.message)
            assertTrue(fake.lines.all { it in READS }, fake.lines.toString())
        }
        adb.answer(line(ListPackages), packages + "package:com.example.other\n")
        adb.answer(line(Getprop("ro.build.version.sdk")), "36\n")
        adb.answer(A11Y, UNBOUND)
        device.checkProfile()
        assertEquals(READS, adb.lines)
    }

    @Test
    fun `the APK is installed in place, and an install that prints no Success fails`() {
        val apk = Path.of("/tmp/app-debug.apk")
        adb.answer(
            line(Install(apk)),
            out("Performing Streamed Install\nSuccess\n"),
            out("Failure [INSTALL_FAILED_X]\n"),
        )
        adb.answer(line(OwnApkPath), "package:$INSTALLED\n")
        adb.answer(line(Sha256Sum(INSTALLED)), "$SHA256  $INSTALLED\n")
        device.install(apk, SHA256)
        assertEquals(listOf("install -r /tmp/app-debug.apk", line(OwnApkPath), line(Sha256Sum(INSTALLED))), adb.lines)
        assertThrows<AdbException> { device.install(apk, SHA256) }
    }

    @Test
    fun `an installed APK that is not the one given fails, and so does one the device does not show`() {
        val apk = Path.of("/tmp/app-debug.apk")
        adb.answer(line(Install(apk)), "Success\n")
        adb.answer(line(OwnApkPath), "package:$INSTALLED\n")
        adb.answer(line(Sha256Sum(INSTALLED)), "${"0".repeat(64)}  $INSTALLED\n")
        val other = assertThrows<DeviceStateException> { device.install(apk, SHA256) }
        assertEquals("the installed APK's SHA-256 is ${"0".repeat(64)}, not $SHA256 as $apk's", other.message)
        val outputs =
            listOf(
                "" to "pm path printed 0 lines for this app, not one",
                "package:$INSTALLED\npackage:/data/app/~~x==/dev.phoneagent-y==/split_a.apk\n" to
                    "pm path printed 2 lines for this app, not one",
                "$INSTALLED\n" to "pm path printed a line that names no APK",
                "package:/data/app/~~a1b2==/dev.phoneagent-c3 d4==/base.apk\n" to
                    "pm path printed a path that is not an installed APK's",
                "package:/data/app/../local/tmp/base.apk\n" to "pm path printed a path that is not an installed APK's",
                "package:/sdcard/base.apk\n" to "pm path printed a path that is not an installed APK's",
            )
        for ((printed, problem) in outputs) {
            val fake = FakeAdb()
            fake.answer(line(Install(apk)), "Success\n")
            fake.answer(line(OwnApkPath), printed)
            val failure = assertThrows<AdbException> { BatchDevice(fake, TEST_DEVICE).install(apk, SHA256) }
            assertEquals(problem, failure.message)
        }
        val unsummed = FakeAdb()
        unsummed.answer(line(Install(apk)), "Success\n")
        unsummed.answer(line(OwnApkPath), "package:$INSTALLED\n")
        unsummed.answer(line(Sha256Sum(INSTALLED)), "sha256sum: $INSTALLED: Permission denied\n")
        val failure = assertThrows<AdbException> { BatchDevice(unsummed, TEST_DEVICE).install(apk, SHA256) }
        assertEquals("sha256sum printed no SHA-256", failure.message)
    }

    @Test
    fun `the originals are read on their own, and preparing changes them, keeping the other services`() {
        for (key in listOf(WINDOW, TRANSITION, STAY_ON, A11Y_ON)) adb.answer(get(key), "null\n")
        adb.answer(get(ENABLED), "com.example.reader/.Reader\n")
        adb.answer(get(ANIMATOR), "0.5\n")
        adb.answer(A11Y, out(UNBOUND), out(BOUND))
        adb.answer(FOCUS, out(OTHER_FOCUS), out(LAUNCHER_FOCUS))
        val originals = device.originals()
        assertEquals(RESTORED.map(::get), adb.lines)
        adb.lines.clear()
        val done = Prepared()
        device.prepare(PORTS, done)
        assertEquals(
            mapOf(
                WINDOW to null,
                TRANSITION to null,
                ANIMATOR to "0.5",
                STAY_ON to null,
                ENABLED to READER,
                A11Y_ON to null,
            ),
            originals.values,
        )
        assertEquals(
            listOf(
                put(WINDOW, "0"),
                put(TRANSITION, "0"),
                put(ANIMATOR, "0"),
                put(STAY_ON, "7"),
                get(ENABLED),
                put(ENABLED, "$READER:$SERVICE"),
                put(A11Y_ON, "1"),
                A11Y,
                A11Y,
                "reverse --list",
                "reverse --no-rebind tcp:3425 tcp:3425",
                "reverse --no-rebind tcp:8099 tcp:8099",
                "forward --list",
                "forward --no-rebind tcp:47311 tcp:47311",
                sh("input", "keyevent", "KEYCODE_WAKEUP"),
                sh("wm", "dismiss-keyguard"),
                sh("input", "keyevent", "KEYCODE_HOME"),
                FOCUS,
                FOCUS,
            ),
            adb.lines,
        )
        assertEquals(2, pauses)
        assertEquals(RESTORED.toSet(), done.settings)
        assertEquals(listOf(3425, 8099), done.reversed)
        assertEquals(47311, done.forwarded)
    }

    @Test
    fun `a preparation that fails halfway has noted what it changed, and the teardown undoes only that`() {
        adb.answer(get(ENABLED), "$READER\n")
        adb.answer(A11Y, out(UNBOUND), out(BOUND), out(BOUND), out(UNBOUND))
        adb.answer("reverse --no-rebind tcp:8099 tcp:8099", out("", exit = 1, stderr = "error: closed"))
        adb.answer(line(PidofHelper), out("", exit = 1))
        val done = Prepared()
        assertThrows<AdbException> { device.prepare(PORTS, done) }
        assertEquals(listOf(3425), done.reversed)
        assertEquals(null, done.forwarded)
        adb.lines.clear()
        val originals = Originals(RESTORED.associateWith { "1" })
        assertEquals(emptyList<String>(), device.tearDown(done, originals))
        assertEquals(
            listOf(
                "reverse --remove tcp:3425",
                get(ENABLED),
                put(ENABLED, READER),
                A11Y,
                A11Y,
                sh("pm", "clear", "dev.phoneagent"),
            ) + RESTORED.map { put(it, "1") } + line(PidofHelper),
            adb.lines,
        )
    }

    @Test
    fun `a forward whose result is not known is removed only where it is listed as made, else left`() {
        val otherwise =
            "removing the forward of 47311: the computer's port 47311 forwarded is mapped otherwise than " +
                "this batch may have made it: left as it is"
        val cases =
            listOf(
                "" to emptyList(),
                "emulator-5554 tcp:47311 tcp:47311\n" to emptyList(),
                "emulator-5556 tcp:47311 tcp:47311\n" to listOf(otherwise),
            )
        for ((listed, problems) in cases) {
            val fake = FakeAdb()
            fake.answer(A11Y, UNBOUND)
            fake.answer(line(ForwardList), listed)
            fake.answer(line(PidofHelper), out("", exit = 1))
            val done =
                Prepared("emulator-5554").apply {
                    forwarded = 47311
                    unsure += PortMapping(PortMapping.Direction.FORWARD, 47311)
                }
            assertEquals(problems, BatchDevice(fake, TEST_DEVICE) {}.tearDown(done, Originals(emptyMap())), listed)
            val removed = "forward --remove tcp:47311" in fake.lines
            assertEquals(listed.startsWith("emulator-5554"), removed, fake.lines.toString())
        }
    }

    @Test
    fun `a port mapped already, by anyone, is refused, not taken over, and the teardown leaves it`() {
        val lists =
            listOf(
                ReverseList to "emulator-5554 tcp:8099 tcp:8099\n" to "the device's port 8099 is reversed already",
                ForwardList to "emulator-5556 tcp:47311 tcp:9000\n" to "the computer's port 47311 is forwarded already",
            )
        for ((listed, problem) in lists) {
            val fake = FakeAdb()
            fake.answer(A11Y, out(UNBOUND), out(BOUND))
            fake.answer(line(listed.first), listed.second)
            val done = Prepared()
            val refused = assertThrows<DeviceStateException> { BatchDevice(fake, TEST_DEVICE) {}.prepare(PORTS, done) }
            assertTrue(problem in refused.message.orEmpty(), refused.message)
            val taken = if (listed.first == ReverseList) "reverse --no-rebind tcp:8099" else "forward --no-rebind"
            assertTrue(fake.lines.none { it.startsWith(taken) }, fake.lines.toString())
            assertEquals(if (listed.first == ReverseList) listOf(3425) else listOf(3425, 8099), done.reversed)
            assertEquals(null, done.forwarded)
        }
    }

    @Test
    fun `a preparation that stopped before the service leaves its setting alone, and clears the app only unbound`() {
        adb.answer(put(TRANSITION, "0"), out("", exit = 1, stderr = "boom"))
        adb.answer(line(PidofHelper), out("", exit = 1))
        val done = Prepared()
        assertThrows<AdbException> { device.prepare(PORTS, done) }
        assertEquals(setOf(WINDOW, TRANSITION), done.settings)
        val originals = Originals(RESTORED.associateWith { "1" })
        val cases = listOf(UNBOUND to emptyList(), BOUND to listOf(BOUND_PROBLEM, NOT_CLEARED))
        for ((service, problems) in cases) {
            val fake = FakeAdb()
            fake.answer(A11Y, service)
            fake.answer(line(PidofHelper), out("", exit = 1))
            assertEquals(problems, BatchDevice(fake, TEST_DEVICE) {}.tearDown(done, originals))
            val clear = if (problems.isEmpty()) listOf(sh("pm", "clear", "dev.phoneagent")) else emptyList()
            val puts = listOf(put(WINDOW, "1"), put(TRANSITION, "1"))
            assertEquals(listOf(A11Y) + clear + puts + line(PidofHelper), fake.lines)
        }
    }

    @Test
    fun `the service already enabled is not added again, and is bound by its label or its class name`() {
        adb.answer(get(ENABLED), "$SERVICE\n")
        adb.answer(A11Y, out(UNBOUND), out(BOUND_BY_CLASS))
        adb.answer(FOCUS, LAUNCHER_FOCUS)
        device.prepare(PORTS, Prepared())
        val putsServices = sh("settings", "put", "secure", ENABLED.key) + " "
        assertTrue(adb.lines.none { it.startsWith(putsServices) }, adb.lines.toString())
        assertTrue(put(A11Y_ON, "1") in adb.lines, adb.lines.toString())
        assertEquals(1, pauses)
    }

    @Test
    fun `a service that crashes, or never binds, stops the preparation`() {
        adb.answer(A11Y, out(UNBOUND), out(CRASHED))
        val crashed = assertThrows<DeviceStateException> { device.prepare(PORTS, Prepared()) }
        assertTrue("crashed" in crashed.message.orEmpty(), crashed.message)
        val never = FakeAdb()
        never.answer(A11Y, UNBOUND)
        val unbound =
            assertThrows<DeviceStateException> { BatchDevice(never, TEST_DEVICE) {}.prepare(PORTS, Prepared()) }
        assertEquals("this app's accessibility service is not bound", unbound.message)
        assertEquals(LOOKS, never.lines.count { it == A11Y })
        assertTrue(never.lines.none { it.startsWith("reverse") })
    }

    @Test
    fun `before a task the service must be bound, the animations off and the launcher focused`() {
        adb.answer(A11Y, BOUND)
        adb.answer(get(WINDOW), "0\n")
        adb.answer(get(TRANSITION), "0\n")
        adb.answer(get(ANIMATOR), "0\n")
        adb.answer(FOCUS, LAUNCHER_FOCUS)
        device.checkBeforeTask()
        assertEquals(
            listOf(A11Y, get(WINDOW), get(TRANSITION), get(ANIMATOR), WAKE, DISMISS, FOCUS),
            adb.lines,
        )
        val animationsOff = listOf(WINDOW, TRANSITION, ANIMATOR).associate { get(it) to "0\n" }
        val ready = mapOf(A11Y to BOUND, FOCUS to LAUNCHER_FOCUS) + animationsOff
        val cases =
            listOf(
                "not bound" to mapOf(A11Y to UNBOUND),
                "crashed" to mapOf(A11Y to CRASHED),
                "is 1, not 0" to mapOf(get(TRANSITION) to "1\n"),
                "does not have the focus" to mapOf(FOCUS to OTHER_FOCUS),
            )
        for ((problem, change) in cases) {
            val fake = FakeAdb()
            for ((command, output) in ready + change) fake.answer(command, output)
            val failure =
                assertThrows<DeviceStateException>(problem) { BatchDevice(fake, TEST_DEVICE) {}.checkBeforeTask() }
            assertTrue(problem in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun `the teardown unmaps, turns the service off and awaits it unbound before clearing the app, then puts back`() {
        adb.answer(get(ENABLED), "$READER:$SERVICE\n")
        adb.answer(A11Y, out(BOUND), out(UNBOUND))
        adb.answer(line(PidofHelper), out("", exit = 1))
        val originals = Originals(mapOf(ANIMATOR to "0.5", STAY_ON to null, ENABLED to READER, A11Y_ON to "1"))
        assertEquals(emptyList<String>(), device.tearDown(everything(), originals))
        assertEquals(
            listOf(
                "reverse --remove tcp:3425",
                "reverse --remove tcp:8099",
                "forward --remove tcp:47311",
                get(ENABLED),
                put(ENABLED, READER),
                A11Y,
                A11Y,
                sh("pm", "clear", "dev.phoneagent"),
                put(ANIMATOR, "0.5"),
                sh("settings", "delete", "global", "stay_on_while_plugged_in"),
                put(ENABLED, READER),
                put(A11Y_ON, "1"),
                line(PidofHelper),
            ),
            adb.lines,
        )
    }

    @Test
    fun `what a batch left is put back as its teardown would, with no helper looked for, then its test data deleted`() {
        adb.answer(get(ENABLED), "$READER:$SERVICE\n")
        adb.answer(A11Y, out(BOUND), out(UNBOUND))
        adb.answer(RAW_QUERY, "Row: 0 _id=14, display_name=测试-李四\n")
        adb.answer(line(Ls), "临时-1.txt\n")
        val left = Originals(mapOf(WINDOW to "1.0", ENABLED to READER, FONT to null))
        assertEquals(emptyList<String>(), restoreLeft(adb, device, left))
        assertEquals(
            listOf(
                get(ENABLED),
                put(ENABLED, READER),
                A11Y,
                A11Y,
                sh("pm", "clear", "dev.phoneagent"),
                put(WINDOW, "1.0"),
                put(ENABLED, READER),
                sh("settings", "delete", "system", "font_scale"),
                RAW_QUERY,
                line(ContentDelete(ContentUri.RAW_CONTACTS, listOf(Equals(Column.ID, "14")))),
                line(Ls),
                line(Rm("临时-1.txt")),
            ),
            adb.lines,
        )
    }

    @Test
    fun `a step of putting back what a batch left that fails is reported, and the rest still run`() {
        adb.answer(A11Y, UNBOUND)
        adb.answer(put(WINDOW, "1.0"), out("", exit = 1, stderr = "boom"))
        adb.answer(RAW_QUERY, out("", exit = 1, stderr = "offline"))
        adb.answer(line(Ls), out("", exit = 1, stderr = "offline"))
        val left = Originals(mapOf(WINDOW to "1.0", STAY_ON to "0"))
        assertEquals(
            listOf(
                "putting back $WINDOW: adb ${put(WINDOW, "1.0")} exited 1: boom",
                "deleting the test contacts: adb $RAW_QUERY exited 1: offline",
                "deleting the files in /sdcard/Download/eval: ls /sdcard/Download/eval exited 1: offline",
            ),
            restoreLeft(adb, device, left),
        )
        assertTrue(put(STAY_ON, "0") in adb.lines, adb.lines.toString())
        assertTrue(sh("pm", "clear", "dev.phoneagent") in adb.lines, adb.lines.toString())
    }

    @Test
    fun `the service alone enabled is deleted from the setting when turned off`() {
        adb.answer(get(ENABLED), "$SERVICE\n")
        adb.answer(A11Y, UNBOUND)
        adb.answer(line(PidofHelper), out("", exit = 1))
        assertEquals(emptyList<String>(), device.tearDown(everything(), Originals(emptyMap())))
        assertTrue(sh("settings", "delete", "secure", ENABLED.key) in adb.lines, adb.lines.toString())
    }

    @Test
    fun `a teardown step that fails is reported and the rest still run, but a bound service keeps the app uncleared`() {
        adb.answer("reverse --remove tcp:3425", out("", exit = 1, stderr = "listener not found"))
        adb.answer(get(ENABLED), "$SERVICE\n")
        adb.answer(A11Y, BOUND)
        adb.answer(line(PidofHelper), "4242\n")
        val problems = device.tearDown(everything(), Originals(mapOf(STAY_ON to "0")))
        assertEquals(
            listOf(
                "removing the reverse of 3425: adb reverse --remove tcp:3425 exited 1: listener not found",
                "turning this app's accessibility service off: this app's accessibility service is still bound",
                "dev.phoneagent is not cleared, as its accessibility service may still be bound",
                "a helper process of dev.phoneagent is left",
            ),
            problems,
        )
        assertTrue(sh("pm", "clear", "dev.phoneagent") !in adb.lines)
        assertTrue("reverse --remove tcp:8099" in adb.lines && put(STAY_ON, "0") in adb.lines, adb.lines.toString())
    }

    private companion object {
        const val INSTALLED = "/data/app/~~a1b2==/dev.phoneagent-c3d4==/base.apk"
        val SHA256 = "5e".repeat(32)
        val WINDOW = SettingKey(Namespace.GLOBAL, "window_animation_scale")
        val TRANSITION = SettingKey(Namespace.GLOBAL, "transition_animation_scale")
        val ANIMATOR = SettingKey(Namespace.GLOBAL, "animator_duration_scale")
        val STAY_ON = SettingKey(Namespace.GLOBAL, "stay_on_while_plugged_in")
        val ENABLED = SettingKey(Namespace.SECURE, "enabled_accessibility_services")
        val A11Y_ON = SettingKey(Namespace.SECURE, "accessibility_enabled")
        val RESTORED = listOf(WINDOW, TRANSITION, ANIMATOR, STAY_ON, ENABLED, A11Y_ON)
        val FONT = SettingKey(Namespace.SYSTEM, "font_scale")
        val PORTS = BatchPorts(reversed = listOf(3425, 8099), toolServer = 47311)
        val A11Y = line(DumpsysAccessibility)
        val FOCUS = line(DumpsysWindowFocus)
        val WAKE = sh("input", "keyevent", "KEYCODE_WAKEUP")
        val DISMISS = sh("wm", "dismiss-keyguard")
        val READS = listOf(line(ListPackages), line(Getprop("ro.build.version.sdk")), A11Y)
        val LAUNCHER_FOCUS = "  mCurrentFocus=Window{1 u0 ${TEST_DEVICE.launcher}/.Launcher}\n"
        const val OTHER_FOCUS = "  mCurrentFocus=Window{2 u0 com.android.chrome/com.google.android.apps.chrome.Main}\n"
        const val SERVICE = "dev.phoneagent/dev.phoneagent.app.service.AgentAccessibilityService"
        const val READER = "com.example.reader/.Reader"
        const val LOOKS = 40

        // The enabled line names the service in every state: only the bound and crashed lines count.
        const val ENABLED_LINE = "     Enabled services:{{$SERVICE}}\n"
        const val UNBOUND =
            "User state[\n     Bound services:{}\n$ENABLED_LINE     Binding services:{}\n     Crashed services:{}\n"
        const val BOUND =
            "User state[\n     Bound services:{Service[label=PhoneAgent 屏幕控制, feedbackType[FEEDBACK_GENERIC]]}\n" +
                "$ENABLED_LINE     Crashed services:{}\n"
        const val BOUND_BY_CLASS =
            "User state[\n     Bound services:{Service[label=dev.phoneagent.app.service.AgentAccessibilityService]}\n" +
                "$ENABLED_LINE     Crashed services:{}\n"
        const val CRASHED =
            "User state[\n     Bound services:{}\n$ENABLED_LINE     Crashed services:{{$SERVICE}}\n"

        const val BOUND_PROBLEM =
            "reading this app's accessibility service: this app's accessibility service is still bound"
        const val NOT_CLEARED = "dev.phoneagent is not cleared, as its accessibility service may still be bound"

        /** What a preparation that ran to the end with [PORTS] noted. */
        fun everything(): Prepared =
            Prepared().apply {
                settings += RESTORED
                reversed += PORTS.reversed
                forwarded = PORTS.toolServer
            }

        fun get(key: SettingKey): String = sh("settings", "get", key.ns.wire, key.key)

        fun put(
            key: SettingKey,
            value: String,
        ): String = sh("settings", "put", key.ns.wire, key.key, value)
    }
}
