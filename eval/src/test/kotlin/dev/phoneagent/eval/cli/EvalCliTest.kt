package dev.phoneagent.eval.cli

import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.harness.BatchEnd
import dev.phoneagent.eval.harness.DEVICES
import dev.phoneagent.eval.harness.LiveConfig
import dev.phoneagent.eval.harness.LiveEnd
import dev.phoneagent.eval.harness.LiveKind
import dev.phoneagent.eval.harness.LiveOptions
import dev.phoneagent.eval.harness.LiveReport
import dev.phoneagent.eval.harness.LiveRunner
import dev.phoneagent.eval.harness.POLICY_RULES
import dev.phoneagent.eval.harness.PlannedRun
import dev.phoneagent.eval.harness.READ_TASK
import dev.phoneagent.eval.harness.RunDirWriter
import dev.phoneagent.eval.harness.RunSpec
import dev.phoneagent.eval.harness.TASKS
import dev.phoneagent.eval.harness.answered
import dev.phoneagent.eval.harness.record
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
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

    private val batches = mutableListOf<Pair<LiveOptions, LiveKind>>()

    private fun cli(
        args: List<String>,
        env: Map<String, String> = emptyMap(),
        end: LiveEnd = LiveEnd(BatchEnd(listOf(RUN), emptyList(), null), emptyList(), null),
    ): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code =
            runCli(args, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8), env) { o, k ->
                batches += o to k
                LiveRunner { LiveReport(root, end) }
            }
        return Run(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    @Test
    fun `without a runner given, a live command makes the real batch, which reads the checkout before adb`() {
        val err = ByteArrayOutputStream()
        val code =
            runCli(
                listOf("probe") + PROBE,
                PrintStream(ByteArrayOutputStream()),
                PrintStream(err, true, Charsets.UTF_8),
            )
        val said = err.toString(Charsets.UTF_8)
        assertEquals(BROKEN, code, said)
        assertTrue(said.startsWith("evalProbe: ") && "/checkout/eval/devices" in said, said)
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
    fun aLiveBatchTakesItsValuesAndTheKeyAndSaysHowItRan() {
        val run = cli(listOf("run") + LIVE, mapOf("PA_EVAL_API_KEY" to "k"))
        assertEquals(JUDGED, run.code)
        assertEquals("ran 1 runs, 0 not run; summary in $root\n", run.out)
        assertEquals("", run.err)
        val (options, kind) = batches.single()
        assertEquals(listOf("first-task", "second-task"), options.tasks)
        assertEquals(5, (kind as LiveKind.Tasks).config.maxRequests)
    }

    @Test
    fun aProbeTakesItsValuesWithoutTheKeyAndSaysHowItRan() {
        val probe = cli(listOf("probe") + PROBE)
        assertEquals(JUDGED, probe.code)
        assertEquals("probed 1 tasks, 0 not probed; results in $root\n", probe.out)
        assertEquals("", probe.err)
        val (options, kind) = batches.single()
        assertEquals(listOf("first-task", "second-task"), options.tasks)
        assertEquals(LiveKind.Probe, kind)
        val stopped = LiveEnd(BatchEnd(listOf(RUN), listOf(RUN), "the device was lost"), listOf("a port is left"), null)
        val second = cli(listOf("probe") + PROBE, end = stopped)
        assertEquals(STOPPED, second.code)
        assertEquals(
            "probed 1 tasks, 1 not probed; results in $root\n" +
                "stopped: the device was lost\nteardown left: a port is left\n",
            second.out,
        )
    }

    @Test
    fun aProbeTakesNoValueOfTheModelsOrOfModesAndRepeats() {
        for (extra in listOf("eval.maxRequests=5", "eval.modes=A", "eval.repeats=2", "eval.tools=true")) {
            val probe = cli(listOf("probe") + PROBE + extra)
            assertEquals(BROKEN, probe.code, extra)
            assertEquals("evalProbe: -P${extra.substringBefore('=')} is not a value evalProbe takes\n", probe.err)
        }
        val twice = cli(listOf("probe") + PROBE + "eval.device=other")
        assertEquals("evalProbe: -Peval.device is given twice\n", twice.err)
        assertEquals(emptyList<Pair<LiveOptions, LiveKind>>(), batches)
    }

    @Test
    fun aLiveBatchThatStoppedOrLeftTheDeviceUnrestoredSaysSo() {
        val stopped = LiveEnd(BatchEnd(listOf(RUN), listOf(RUN), "the budget is spent"), emptyList(), null)
        val left = LiveEnd(BatchEnd(listOf(RUN), emptyList(), null), listOf("a helper process is left"), null)
        val key = mapOf("PA_EVAL_API_KEY" to "k")
        val first = cli(listOf("run") + LIVE, key, stopped)
        assertEquals(STOPPED, first.code)
        assertEquals("ran 1 runs, 1 not run; summary in $root\nstopped: the budget is spent\n", first.out)
        val second = cli(listOf("run") + LIVE, key, left)
        assertEquals(STOPPED, second.code)
        assertEquals("ran 1 runs, 0 not run; summary in $root\nteardown left: a helper process is left\n", second.out)
    }

    @Test
    fun aLiveBatchWithAWrongValueRunsNothing() {
        val key = mapOf("PA_EVAL_API_KEY" to "k")
        val cases =
            listOf(
                Triple(LIVE, emptyMap(), "evalRun: PA_EVAL_API_KEY is not set\n"),
                Triple(LIVE + "eval.repeats=2" + "eval.apk=/b.apk", key, "evalRun: -Peval.apk is given twice\n"),
                Triple(
                    LIVE + "eval.runDir=/r" + "eval.maxRequest=5",
                    key,
                    "evalRun: -Peval.maxRequest is not a value evalRun takes\n",
                ),
                Triple(LIVE - "eval.serial=emulator-5554", key, "evalRun: -Peval.serial is required\n"),
            )
        for ((values, env, problem) in cases) {
            val run = cli(listOf("run") + values, env)
            assertEquals(BROKEN, run.code, problem)
            assertEquals(problem, run.err)
            assertEquals("", run.out)
        }
        assertEquals(emptyList<Pair<LiveOptions, LiveKind>>(), batches)
    }

    @Test
    fun anyOtherCommandLineIsAUsageError() {
        val usage =
            "usage: judge <runDir> <tasksDir> <devicesDir> <policyRules>\n       run eval.<name>=<value>...\n" +
                "       probe eval.<name>=<value>...\n"
        val full = judge(root)
        assertAll(
            listOf(
                emptyList(),
                listOf("judge"),
                full.dropLast(1),
                full + "extra",
                listOf("rejudge") + full.drop(1),
                listOf("run", "eval.maxRequests=5", "maxRequests=5"),
                listOf("probe", "eval.device=d", "device=d"),
                listOf("Probe") + PROBE,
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

    private companion object {
        val RUN = PlannedRun(appsTask("browser"), RunMode.B, 1)
        val PROBE =
            listOf(
                "eval.device=emulator-api36-play",
                "eval.serial=emulator-5554",
                "eval.testDevices=emulator-5554",
                "eval.adb=/sdk/platform-tools/adb",
                "eval.apk=/build/app-debug.apk",
                "eval.tasks=first-task,second-task",
                "eval.runs=/build/eval-runs",
                "eval.commit=${"a".repeat(40)}",
                "eval.dirty=false",
                "eval.tasksDir=/checkout/eval/tasks",
                "eval.devicesDir=/checkout/eval/devices",
                "eval.policyRules=/checkout/docs/design/policy-rules.md",
                "eval.files=/checkout/eval/tasks/files",
            )
        val LIVE =
            PROBE +
                listOf(
                    "eval.maxRequests=5",
                    "eval.modes=A,B",
                    "eval.repeats=1",
                    "eval.allowModel=gpt-6-luna",
                    "eval.protocol=chat",
                    "eval.tools=true",
                    "eval.vision=false",
                    "eval.contextTokens=128000",
                )
    }
}
