package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What is kept of the device after a run: this app's log lines, and the screen on an emulator only. */
class RunSceneTest {
    private val adb = FakeAdb()

    @Test
    fun `the app's own lines and a few system tags are kept, in order, and nothing else`() {
        val kept = appLogLines(LOG, setOf(APP))
        assertEquals(listOf(OWN, CRASH, AM, OWN_LATER), kept)
    }

    @Test
    fun `the adb pairing service's lines are never kept, whatever process logged them`() {
        val pairing = line(APP, "AdbDebuggingManager", "Pairing code: 482913")
        assertEquals(emptyList<String>(), appLogLines(pairing, setOf(APP)))
        val system = line(SYSTEM, "AdbDebuggingManager", "starting pairing")
        assertEquals(emptyList<String>(), appLogLines(system, setOf(APP)))
    }

    @Test
    fun `a kept line that tells a pairing code is dropped`() {
        val told = line(APP, "PhoneAgent", "the PAIRING code is 482913")
        assertEquals(listOf(OWN), appLogLines(listOf(OWN, told).joinToString("\n"), setOf(APP)))
    }

    @Test
    fun `without the app's process only the system tags are kept`() {
        adb.answer(line(PidofApp), out("", exit = 1))
        adb.answer(line(LogcatRecent), LOG)
        assertEquals(listOf(CRASH, AM).joinToString("\n", postfix = "\n"), runScene(adb).logcat)
    }

    @Test
    fun `the scene holds the app's lines, and the screen on an emulator`() {
        adb.answer(line(PidofApp), "$APP\n")
        adb.answer(line(LogcatRecent), LOG)
        adb.answer(line(Getprop("ro.boot.qemu")), "1\n")
        adb.answer(line(Screencap), AdbOutput(0, PNG, ""))
        val scene = runScene(adb)
        assertEquals(listOf(OWN, CRASH, AM, OWN_LATER).joinToString("\n", postfix = "\n"), scene.logcat)
        assertArrayEquals(PNG, scene.screen)
    }

    @Test
    fun `an older emulator says so in its kernel property`() {
        adb.answer(line(Getprop("ro.kernel.qemu")), "1\n")
        adb.answer(line(Screencap), AdbOutput(0, PNG, ""))
        assertArrayEquals(PNG, runScene(adb).screen)
    }

    @Test
    fun `a real phone's screen is never taken`() {
        adb.answer(line(PidofApp), "$APP\n")
        adb.answer(line(LogcatRecent), LOG)
        adb.answer(line(Getprop("ro.boot.qemu")), "0\n")
        val scene = runScene(adb)
        assertNull(scene.screen)
        assertTrue(adb.lines.none { it == line(Screencap) }, adb.lines.toString())
    }

    private companion object {
        const val APP = 4242
        const val SYSTEM = 777
        val PNG = byteArrayOf(-119, 80, 78, 71)

        fun line(
            pid: Int,
            tag: String,
            message: String,
            level: Char = 'I',
        ) = "12-11 03:10:00.123  $pid  ${pid + 1} $level $tag: $message"

        val OWN = line(APP, "PhoneAgentServer", "status from the shell: listening")
        val CRASH = line(SYSTEM, "AndroidRuntime", "FATAL EXCEPTION: main", level = 'E')
        val AM = line(SYSTEM, "ActivityManager", "Killing 4242:dev.phoneagent")
        val OTHER = line(SYSTEM, "WindowManager", "focus changed")
        val OWN_LATER = line(APP, "PhoneAgentLoop", "turn 1 ended")
        val LOG =
            listOf("--------- beginning of main", OWN, OTHER, CRASH, AM, "not a log line", OWN_LATER)
                .joinToString("\n", postfix = "\n")
    }
}
