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
    fun `the app's own lines and the system tags' lines about the app are kept, in order, and nothing else`() {
        val kept = appLogLines(LOG, setOf(APP))
        assertEquals(listOf(OWN, CRASH, AM, AM_PID, OWN_LATER), kept)
    }

    @Test
    fun `a system tag's line about another app, or naming the app or a pid only as part of more, is not kept`() {
        val others =
            listOf(
                "START u0 {act=android.intent.action.VIEW dat=https://mail.example/inbox?id=42 cmp=com.other/.Main}",
                "START u0 {cmp=com.other.dev.phoneagent/.Main}",
                "START u0 {cmp=dev.phoneagentx/.Main}",
                "Process 42420 exited due to signal 9",
                "Process 14242 exited due to signal 9",
            ).map { line(SYSTEM, "ActivityTaskManager", it) }
        assertEquals(emptyList<String>(), appLogLines(others.joinToString("\n"), setOf(APP)))
        val own = line(SYSTEM, "ActivityTaskManager", "START u0 {cmp=dev.phoneagent/.MainActivity}")
        assertEquals(listOf(own), appLogLines(own, setOf(APP)))
        val byTid = line(SYSTEM, "ActivityManager", "focus changed").replace("  ${SYSTEM + 1} ", "  $APP ")
        assertEquals(emptyList<String>(), appLogLines(byTid, setOf(APP)), "the pid is looked for in the message")
    }

    @Test
    fun `a system tag's line is kept for the app's pid in each field that tag writes a pid in`() {
        val lines =
            listOf(
                line(SYSTEM, "AndroidRuntime", "Process: com.example.helper, PID: $APP"),
                line(SYSTEM, "ActivityManager", "PID: $APP"),
                line(SYSTEM, "ActivityManager", "Process com.example.other (pid $APP) has died: fg TOP"),
                line(SYSTEM, "ActivityManager", "Start proc $APP:com.example.helper/u0a201 for service"),
                line(SYSTEM, "ActivityManager", "Killing $APP:com.example.helper/u0a201 (adj 0): crash"),
                line(SYSTEM, "ActivityManager", "Process $APP exited due to signal 9 (Killed)"),
                line(SYSTEM, "ActivityManager", "Force removing ActivityRecord pid=$APP"),
                line(SYSTEM, "ActivityTaskManager", "Launch timeout for (pid $APP)"),
                line(SYSTEM, "ActivityTaskManager", "Moving to STOPPED pid=$APP"),
                line(SYSTEM, "ActivityManager", "Force stopping dev.phoneagent."),
            )
        assertEquals(lines, appLogLines(lines.joinToString("\n"), setOf(APP)))
    }

    @Test
    fun `the lines of a process of the app that crashed and is gone are kept, as its crash names it`() {
        val dead = 4321
        val lines =
            listOf(
                line(dead, "AndroidRuntime", "FATAL EXCEPTION: main", level = 'E'),
                line(dead, "AndroidRuntime", "Process: dev.phoneagent, PID: $dead", level = 'E'),
                line(dead, "AndroidRuntime", "java.lang.IllegalStateException: boom", level = 'E'),
                line(
                    dead,
                    "AndroidRuntime",
                    "\tat dev.phoneagent.app.MainActivity.onCreate(MainActivity.kt:10)",
                    level = 'E',
                ),
                line(dead, "AndroidRuntime", "\tat android.app.Activity.performCreate(Activity.java:1)", level = 'E'),
            )
        assertEquals(lines, appLogLines(lines.joinToString("\n"), setOf(APP)))
    }

    @Test
    fun `a process the system started as the app's has its lines kept, also one of the app's own processes`() {
        val started = 5005
        val helper = 5006
        val lines =
            listOf(
                line(SYSTEM, "ActivityManager", "Start proc $started:dev.phoneagent/u0a201 for top-activity"),
                line(SYSTEM, "ActivityManager", "Start proc $helper:dev.phoneagent:helper/u0a201 for service"),
                line(started, "PhoneAgentLoop", "turn 1 ended"),
                line(helper, "PhoneAgentHelper", "ready"),
            )
        assertEquals(lines, appLogLines(lines.joinToString("\n"), emptySet()))
    }

    @Test
    fun `a crash line another process wrote keeps none of the lines of the process it names`() {
        val forger = 7007
        val forged =
            listOf(
                line(forger, "AndroidRuntime", "Process: dev.phoneagent, PID: $SYSTEM"),
                line(SYSTEM, "WifiService", "connected to the network HomeNet"),
                line(SYSTEM, "NotificationService", "posted a message from Alice"),
            )
        assertEquals(forged.take(1), appLogLines(forged.joinToString("\n"), setOf(APP)), "a crash is its own")
    }

    @Test
    fun `a process the system started as the app's has its lines kept from then on, not another app's before`() {
        val reused = 5005
        val earlier =
            listOf(
                line(reused, "OtherApp", "signed in as someone"),
                line(SYSTEM, "ActivityManager", "Process com.example.other (pid $reused) has died: fg  TOP"),
                line(SYSTEM, "ActivityManager", "Start proc $reused:dev.phoneagent/u0a201 for top-activity"),
                line(reused, "PhoneAgentLoop", "turn 1 ended"),
            )
        assertEquals(earlier.drop(2), appLogLines(earlier.joinToString("\n"), emptySet()), "from its start on")
    }

    @Test
    fun `a process named as another app's, or by a tag that does not tell of processes, keeps none of its lines`() {
        val other = 6006
        val announced =
            listOf(
                line(other, "AndroidRuntime", "Process: dev.phoneagent.sample, PID: $other"),
                line(other, "AndroidRuntime", "Child Process: dev.phoneagent, PID: $other"),
                line(SYSTEM, "ActivityManager", "Start proc $other:dev.phoneagentx/u0a202 for service"),
                line(SYSTEM, "ActivityTaskManager", "Start proc $other:dev.phoneagent/u0a201 for service"),
                line(other, "SomeApp", "Process: dev.phoneagent, PID: $other"),
                line(SYSTEM, "ActivityManager", "Not Start proc $other:dev.phoneagent/u0a201 for service"),
            )
        for (announcing in announced) {
            val log = listOf(announcing, line(other, "SomeApp", "its own line")).joinToString("\n")
            assertTrue(line(other, "SomeApp", "its own line") !in appLogLines(log, emptySet()), announcing)
        }
    }

    @Test
    fun `a pid field only as the end of a longer name, or a process's id not first in the message, keeps no line`() {
        val lines =
            listOf(
                line(SYSTEM, "ActivityManager", "Force removing ActivityRecord ppid=$APP"),
                line(SYSTEM, "ActivityTaskManager", "Moving to STOPPED ppid=$APP"),
                line(SYSTEM, "ActivityManager", "Force removing ActivityRecord caller_pid=$APP"),
                line(SYSTEM, "ActivityTaskManager", "Moving to STOPPED app2pid=$APP"),
                line(SYSTEM, "ActivityManager", "Process: com.example.other, PPID: $APP"),
                line(SYSTEM, "AndroidRuntime", "Process: com.example.other, PPID: $APP"),
                line(SYSTEM, "ActivityManager", "Delayed Start proc $APP:com.example.other/u0a201 for service"),
                line(SYSTEM, "ActivityManager", "Not Killing $APP:com.example.other/u0a201 (adj 0): kept"),
                line(SYSTEM, "ActivityManager", "Child Process $APP exited due to signal 9"),
            )
        for (line in lines) assertEquals(emptyList<String>(), appLogLines(line, setOf(APP)), line)
    }

    @Test
    fun `a pid outside the fields a tag writes one in, or a longer package's name, keeps no line`() {
        val lines =
            listOf(
                line(SYSTEM, "ActivityManager", "Start proc 9:com.example.other/u$APP for service"),
                line(SYSTEM, "ActivityManager", "Killing 9:com.example.other/u0a201 (adj $APP): empty"),
                line(SYSTEM, "ActivityTaskManager", "START u0 {cmp=com.other/.Main} from uid $APP callingPid=$APP"),
                line(SYSTEM, "ActivityTaskManager", "Process $APP exited due to signal 9"),
                line(SYSTEM, "AndroidRuntime", "Process: com.other, pid=$APP"),
                line(SYSTEM, "ActivityManager", "Start proc 9:dev.phoneagent.sample/u0a201 for activity"),
                line(SYSTEM, "ActivityTaskManager", "Displayed dev.phoneagent.sample/.Main: +312ms"),
                line(SYSTEM, "WindowManager", "Process: dev.phoneagent, PID: $APP"),
            )
        assertEquals(emptyList<String>(), appLogLines(lines.joinToString("\n"), setOf(APP)))
    }

    @Test
    fun `the adb pairing service's lines are never kept, whatever process logged them`() {
        val pairing = line(APP, "AdbDebuggingManager", "pairing started on port 37123")
        assertEquals(emptyList<String>(), appLogLines(pairing, setOf(APP)))
        val system = line(SYSTEM, "AdbDebuggingManager", "starting pairing for dev.phoneagent")
        assertEquals(emptyList<String>(), appLogLines(system, setOf(APP)))
    }

    @Test
    fun `a kept line that tells a pairing code is dropped, however it is written`() {
        val told =
            listOf("the PAIRING code is 482913", "updateUIPairCode: 482913", "pair_code=482913", "pairing-code 1")
                .map { line(APP, "PhoneAgent", it) }
        assertEquals(listOf(OWN), appLogLines((listOf(OWN) + told).joinToString("\n"), setOf(APP)))
        assertTrue(tellsOfPairingCode("Pair Code"))
    }

    @Test
    fun `without the app's process only the system tags' lines naming its package are kept`() {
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
        assertEquals(listOf(OWN, CRASH, AM, AM_PID, OWN_LATER).joinToString("\n", postfix = "\n"), scene.logcat)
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
        const val EARLIER = 4100
        val PNG = byteArrayOf(-119, 80, 78, 71)

        fun line(
            pid: Int,
            tag: String,
            message: String,
            level: Char = 'I',
        ) = "12-11 03:10:00.123  $pid  ${pid + 1} $level $tag: $message"

        val OWN = line(APP, "PhoneAgentServer", "status from the shell: listening")
        val CRASH = line(EARLIER, "AndroidRuntime", "Process: dev.phoneagent, PID: $EARLIER", level = 'E')
        val AM = line(SYSTEM, "ActivityManager", "Killing $EARLIER:dev.phoneagent/u0a201 (adj 0): crash")
        val AM_PID = line(SYSTEM, "ActivityManager", "Process $APP exited due to signal 9")
        val OTHER = line(SYSTEM, "WindowManager", "focus changed")
        val OTHER_START = line(SYSTEM, "ActivityTaskManager", "START u0 {cmp=com.other/.Main} from uid 10123")
        val OWN_LATER = line(APP, "PhoneAgentLoop", "turn 1 ended")
        val LOG =
            listOf(
                "--------- beginning of main",
                OWN,
                OTHER,
                CRASH,
                OTHER_START,
                AM,
                AM_PID,
                "not a log line",
                OWN_LATER,
            ).joinToString("\n", postfix = "\n")
    }
}
