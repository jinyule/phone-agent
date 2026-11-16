package dev.phoneagent.eval.cli

import dev.phoneagent.eval.harness.DEVICES
import dev.phoneagent.eval.harness.POLICY_RULES
import dev.phoneagent.eval.harness.READ_TASK
import dev.phoneagent.eval.harness.RunDirWriter
import dev.phoneagent.eval.harness.RunSpec
import dev.phoneagent.eval.harness.TASKS
import dev.phoneagent.eval.harness.answered
import dev.phoneagent.eval.harness.record
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.exists

class EvalCliTest {
    @TempDir
    lateinit var root: Path

    private class Run(
        val code: Int,
        val out: String,
        val err: String,
    )

    private fun cli(args: List<String>): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = runCli(args, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8))
        return Run(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun judge(runDir: Path): List<String> =
        listOf("judge", runDir, TASKS, DEVICES, POLICY_RULES).map {
            it.toString()
        }

    @Test
    fun judgingARunDirectorySaysWhatItJudged() {
        val runs = RunDirWriter(root)
        runs.run(READ_TASK, answered("Android 16"))
        runs.run(
            READ_TASK,
            phone = null,
            RunSpec(
                n = 2,
                record = record(harnessInvalid = HarnessInvalid(HarnessError.DEVICE_LOST, "adb: device offline")),
            ),
        )
        val run = cli(judge(root))
        assertEquals(JUDGED, run.code)
        assertEquals("judged 2 runs (1 invalid); summary in $root\n", run.out)
        assertEquals("", run.err)
        assertEquals(true, root.resolve("summary.json").exists())
    }

    @Test
    fun aBrokenRunDirectorySaysWhyAndJudgesNothing() {
        val run = cli(judge(root.resolve("gone")))
        assertEquals(BROKEN, run.code)
        assertEquals("", run.out)
        assertEquals(
            true,
            run.err.startsWith("evalJudge: cannot read ${root.resolve("gone").resolve("manifest.json")}"),
            run.err,
        )
    }

    @Test
    fun anyOtherCommandLineIsAUsageError() {
        val usage = "usage: judge <runDir> <tasksDir> <devicesDir> <policyRules>\n"
        val full = judge(root)
        assertAll(
            listOf(
                emptyList(),
                listOf("judge"),
                full.dropLast(1),
                full + "extra",
                listOf("rejudge") + full.drop(1),
            ).map { args ->
                {
                    val run = cli(args)
                    assertEquals(USAGE, run.code, "$args")
                    assertEquals(usage, run.err, "$args")
                    assertEquals("", run.out, "$args")
                }
            },
        )
        assertEquals(false, root.resolve("summary.json").exists())
    }
}
