package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.evidence.RunMode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

/** A live batch's runs, device and checkout from the `-P` values, each checked before anything runs. */
class LiveOptionsTest {
    @Test
    fun `the values are read as given, with both modes and one repeat by default`() {
        val options = LiveOptions.of(VALUES)
        assertEquals("emulator-api36-play", options.device)
        assertEquals("emulator-5554", options.serial)
        assertEquals(Path.of("/sdk/adb"), options.adb)
        assertEquals(Path.of("/build/app.apk"), options.apk)
        assertEquals(listOf("open-wifi", "read-version"), options.tasks)
        assertEquals(listOf(RunMode.A, RunMode.B), options.modes)
        assertEquals(1, options.repeats)
        assertEquals(Path.of("/build/runs"), options.runs)
        assertEquals("0123456789abcdef0123456789abcdef01234567", options.commit)
        assertEquals(true, options.dirty)
        assertEquals(Path.of("/c/tasks"), options.tasksDir)
        assertEquals(Path.of("/c/devices"), options.devicesDir)
        assertEquals(Path.of("/c/rules.md"), options.policyRules)
        assertEquals(Path.of("/c/files"), options.files)
        val one = LiveOptions.of(VALUES + ("eval.modes" to "B") + ("eval.repeats" to "10") + ("eval.dirty" to "false"))
        assertEquals(listOf(RunMode.B), one.modes)
        assertEquals(10, one.repeats)
        assertEquals(false, one.dirty)
    }

    @Test
    fun `the runs go task by task, mode by mode, repeat by repeat, and a task not in the checkout fails`() {
        val options = LiveOptions.of(VALUES + ("eval.modes" to "B,A") + ("eval.repeats" to "2"))
        val wifi = appsTask("settings").copy(id = "open-wifi")
        val version = appsTask("settings").copy(id = "read-version")
        val plan = options.plan(mapOf("read-version" to version, "open-wifi" to wifi, "other" to wifi))
        assertEquals(
            listOf(
                PlannedRun(wifi, RunMode.B, 1),
                PlannedRun(wifi, RunMode.B, 2),
                PlannedRun(wifi, RunMode.A, 1),
                PlannedRun(wifi, RunMode.A, 2),
                PlannedRun(version, RunMode.B, 1),
                PlannedRun(version, RunMode.B, 2),
                PlannedRun(version, RunMode.A, 1),
                PlannedRun(version, RunMode.A, 2),
            ),
            plan,
        )
        val missing = assertThrows<LiveConfigException> { options.plan(mapOf("open-wifi" to wifi)) }
        assertEquals("-Peval.tasks names 'read-version', not a task in /c/tasks", missing.message)
    }

    @Test
    fun `a missing or blank required value fails, naming it`() {
        for (name in VALUES.keys) {
            for (values in listOf(VALUES - name, VALUES + (name to " "))) {
                val failure = assertThrows<LiveConfigException>(name) { LiveOptions.of(values) }
                assertEquals("-P$name is required", failure.message)
            }
        }
    }

    @Test
    fun `a value of the wrong form fails, naming it`() {
        val cases =
            listOf(
                "eval.device" to "Emulator 36" to "-Peval.device 'Emulator 36' is not a profile id",
                "eval.serial" to "a b" to "-Peval.serial 'a b' is not an adb serial",
                "eval.testDevices" to "emulator-5554,a b" to
                    "-Peval.testDevices 'emulator-5554,a b' is not a list of adb serials",
                "eval.testDevices" to "emulator-5556, emulator-55541" to
                    "-Peval.serial emulator-5554 is not one of -Peval.testDevices: " +
                    "a batch clears apps and data on its device",
                "eval.tasks" to "open-wifi,open-wifi" to
                    "-Peval.tasks 'open-wifi,open-wifi' is not a list of distinct task ids",
                "eval.tasks" to "open-wifi,X" to "-Peval.tasks 'open-wifi,X' is not a list of distinct task ids",
                "eval.modes" to "A,C" to "-Peval.modes has 'C', not A or B",
                "eval.modes" to "A,A" to "-Peval.modes names a mode twice",
                "eval.repeats" to "0" to "-Peval.repeats '0' is not a count from 1 to 10",
                "eval.repeats" to "11" to "-Peval.repeats '11' is not a count from 1 to 10",
                "eval.repeats" to "two" to "-Peval.repeats 'two' is not a count from 1 to 10",
                "eval.commit" to "0123abc" to "-Peval.commit '0123abc' is not a full commit id",
                "eval.dirty" to "yes" to "-Peval.dirty 'yes' is not true or false",
            )
        for ((value, problem) in cases) {
            val failure = assertThrows<LiveConfigException>(problem) { LiveOptions.of(VALUES + value) }
            assertEquals(problem, failure.message)
        }
    }

    private companion object {
        val VALUES =
            mapOf(
                "eval.device" to "emulator-api36-play",
                "eval.serial" to "emulator-5554",
                "eval.testDevices" to "10.0.0.2:5555, emulator-5554",
                "eval.adb" to "/sdk/adb",
                "eval.apk" to "/build/app.apk",
                "eval.tasks" to "open-wifi, read-version",
                "eval.runs" to "/build/runs",
                "eval.commit" to "0123456789abcdef0123456789abcdef01234567",
                "eval.dirty" to "true",
                "eval.tasksDir" to "/c/tasks",
                "eval.devicesDir" to "/c/devices",
                "eval.policyRules" to "/c/rules.md",
                "eval.files" to "/c/files",
            )
    }
}
