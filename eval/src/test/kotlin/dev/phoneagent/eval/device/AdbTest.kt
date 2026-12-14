package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AdbTest {
    @Test
    fun `a command that exits 0 gives its stdout, any other exit code fails with its stderr`() {
        val adb = FakeAdb()
        adb.answer(line(Getprop("ro.build.version.sdk")), "36\n")
        adb.answer(line(DumpsysAlarm), out("", exit = 255, stderr = "error: device offline\n"))
        assertEquals("36\n", adb.text(Getprop("ro.build.version.sdk")))
        val failure = assertThrows<AdbException> { adb.ok(DumpsysAlarm) }
        assertEquals("adb shell 'dumpsys' 'alarm' exited 255: error: device offline", failure.message)
        assertEquals(255, adb.run(DumpsysAlarm).exitCode, "run itself does not judge the exit code")
    }

    @Test
    fun `a failure says only the first line its command printed on stderr`() {
        val adb = FakeAdb()
        adb.answer(line(DumpsysAlarm), out("", exit = 1, stderr = " \n\t error: closed \nsecond line\n"))
        val failure = assertThrows<AdbException> { adb.ok(DumpsysAlarm) }
        assertEquals("adb shell 'dumpsys' 'alarm' exited 1: error: closed", failure.message)
        assertEquals("", out("", exit = 1, stderr = " \n\n").error)
        val listing = out("", exit = 1, stderr = "ls: files/sessions: Permission denied\nmore\n")
        val app = assertThrows<AdbException> { appDirNames(listing, AppDir.SESSIONS) }
        assertEquals("ls of files/sessions exited 1: ls: files/sessions: Permission denied", app.message)
    }
}
