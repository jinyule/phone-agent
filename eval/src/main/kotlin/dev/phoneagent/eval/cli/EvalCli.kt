package dev.phoneagent.eval.cli

import dev.phoneagent.eval.harness.HarnessException
import dev.phoneagent.eval.harness.LiveCommand
import dev.phoneagent.eval.harness.LiveConfig
import dev.phoneagent.eval.harness.LiveConfigException
import dev.phoneagent.eval.harness.LiveKind
import dev.phoneagent.eval.harness.LiveOptions
import dev.phoneagent.eval.harness.LiveReport
import dev.phoneagent.eval.harness.LiveRunner
import dev.phoneagent.eval.harness.OfflineJudge
import dev.phoneagent.eval.harness.liveCommand
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.file.Path

/**
 * The eval command line. Returns the exit code; anything else on the command line
 * is [USAGE], said on [err].
 *
 * - `judge <runDir> <tasksDir> <devicesDir> <policyRules>` judges a saved run directory again,
 *   offline ([OfflineJudge]); `evalJudge` passes the last three from the checkout. [JUDGED], or
 *   [BROKEN] when the run directory or the checkout's files are not what they should be.
 * - `run <name>=<value>…` runs a live batch ([LiveCommand]) with the `-P` values `evalRun` passes,
 *   each named `eval.<…>` ([LiveOptions], [LiveConfig]), and the model's settings in [env].
 *   [JUDGED] once every run ran and the device was put back; [STOPPED] when the batch stopped
 *   early or its teardown left a problem (both said on [out]); [BROKEN] for a value that is wrong
 *   or checkout files that do not load, before any device is touched.
 * - `probe <name>=<value>…` probes the device with the checkout's tasks ([LiveKind.Probe]), with
 *   the values `evalProbe` passes ([LiveOptions.PROBE_NAMES]); no model, no gateway. Its exit
 *   codes are `run`'s.
 *
 * A name given twice, or one the command does not read, is [BROKEN].
 */
internal fun runCli(
    args: List<String>,
    out: PrintStream,
    err: PrintStream,
    env: Map<String, String> = System.getenv(),
    live: (LiveOptions, LiveKind) -> LiveRunner = ::liveCommand,
): Int {
    val values = args.drop(1)
    val liveLine = args.firstOrNull() in LIVE && values.all(VALUE::matches)
    return when {
        args.size == JUDGE_ARGS && args.first() == "judge" -> checked(err, "evalJudge") { judge(values, out) }
        liveLine && args.first() == "run" -> checked(err, "evalRun") { run(values, env, out, live) }
        liveLine -> checked(err, "evalProbe") { probe(values, out, live) }
        else -> usage(err)
    }
}

private fun usage(err: PrintStream): Int {
    err.println("usage: judge <runDir> <tasksDir> <devicesDir> <policyRules>")
    err.println("       run eval.<name>=<value>...")
    err.println("       probe eval.<name>=<value>...")
    return USAGE
}

/** [action]'s exit code, or [BROKEN] when what it reads is not what it should be (said on [err] as [command]'s). */
private inline fun checked(
    err: PrintStream,
    command: String,
    action: () -> Int,
): Int =
    try {
        action()
    } catch (broken: HarnessException) {
        // The run directory or the checkout is not what the harness writes: say so, do nothing more.
        err.println("$command: ${broken.message}")
        BROKEN
    } catch (wrong: LiveConfigException) {
        // A live batch's value is missing or wrong: nothing was run.
        err.println("$command: ${wrong.message}")
        BROKEN
    }

/** Judges `runDir` against `tasksDir`, `devicesDir` and `policyRules`, in that order in [args]. */
private fun judge(
    args: List<String>,
    out: PrintStream,
): Int {
    val paths = args.map { Path.of(it) }
    val runDir = paths[0]
    val summary = OfflineJudge(tasksDir = paths[1], devicesDir = paths[2], policyRules = paths[3]).judge(runDir)
    out.println("judged ${summary.runs.size} runs (${summary.invalid.size} invalid); summary in $runDir")
    return JUDGED
}

/** Runs the live batch the `eval.<name>=<value>` [args] and [env] describe, by [live]. */
private fun run(
    args: List<String>,
    env: Map<String, String>,
    out: PrintStream,
    live: (LiveOptions, LiveKind) -> LiveRunner,
): Int {
    val props = values(args, LiveOptions.NAMES + LiveConfig.NAMES, "evalRun")
    val config = LiveConfig.of(env, props)
    val report = runBlocking { live(LiveOptions.of(props), LiveKind.Tasks(config)).run() }
    val batch = report.end.batch
    return ended(report, "ran ${batch.ran.size} runs, ${batch.notRun.size} not run; summary in ${report.runDir}", out)
}

/** Probes the device as the `eval.<name>=<value>` [args] describe, by [live]. */
private fun probe(
    args: List<String>,
    out: PrintStream,
    live: (LiveOptions, LiveKind) -> LiveRunner,
): Int {
    val props = values(args, LiveOptions.PROBE_NAMES, "evalProbe")
    val report = runBlocking { live(LiveOptions.of(props), LiveKind.Probe).run() }
    val batch = report.end.batch
    val first = "probed ${batch.ran.size} tasks, ${batch.notRun.size} not probed; results in ${report.runDir}"
    return ended(report, first, out)
}

/** The `eval.<name>=<value>` [args] by name; one given twice, or not in [names], is wrong for [command]. */
private fun values(
    args: List<String>,
    names: Set<String>,
    command: String,
): Map<String, String> {
    val given = args.map { it.substringBefore('=') }
    given.groupBy { it }.filterValues { it.size > 1 }.keys.minOrNull()?.let { name ->
        throw LiveConfigException("-P$name is given twice")
    }
    (given.toSet() - names).minOrNull()?.let { name ->
        throw LiveConfigException("-P$name is not a value $command takes")
    }
    return args.associate { it.substringBefore('=') to it.substringAfter('=') }
}

/** Says on [out] how [report]'s batch ended, [first] first; its exit code. */
private fun ended(
    report: LiveReport,
    first: String,
    out: PrintStream,
): Int {
    val end = report.end
    out.println(first)
    end.batch.stop?.let { out.println("stopped: $it") }
    end.teardown.forEach { out.println("teardown left: $it") }
    return if (end.batch.stop == null && end.teardown.isEmpty()) JUDGED else STOPPED
}

/** Every run was judged and the summary written; a live batch also ran every run and was put back. */
internal const val JUDGED: Int = 0

/** The run directory or the checkout's tasks, profiles or rules could not be used, or a live batch's value is wrong. */
internal const val BROKEN: Int = 1

/** The command line was not one [runCli] knows. */
internal const val USAGE: Int = 2

/** A live batch stopped before its last run, or its teardown left a problem. */
internal const val STOPPED: Int = 3

private const val JUDGE_ARGS = 5
private val VALUE = Regex("eval\\.[A-Za-z]+=.*")
private val LIVE = setOf("run", "probe")
