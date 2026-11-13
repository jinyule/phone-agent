package dev.phoneagent.eval.cli

import dev.phoneagent.eval.harness.HarnessException
import dev.phoneagent.eval.harness.OfflineJudge
import java.io.PrintStream
import java.nio.file.Path

/**
 * The eval command line (design §1.1). `judge <runDir> <tasksDir> <devicesDir> <policyRules>` judges
 * a saved run directory again, offline ([OfflineJudge]); `evalJudge` passes the last three from the
 * checkout. Returns the exit code: [JUDGED], [BROKEN] when the run directory or the checkout's files
 * are not what they should be (said on [err]), [USAGE] for anything else on the command line.
 */
internal fun runCli(
    args: List<String>,
    out: PrintStream,
    err: PrintStream,
): Int {
    if (args.size != JUDGE_ARGS || args.first() != "judge") {
        err.println("usage: judge <runDir> <tasksDir> <devicesDir> <policyRules>")
        return USAGE
    }
    return try {
        judge(args.drop(1).map { Path.of(it) }, out)
    } catch (broken: HarnessException) {
        // The run directory or the checkout is not what the harness writes: say so, judge nothing.
        err.println("evalJudge: ${broken.message}")
        BROKEN
    }
}

/** Judges `runDir` against `tasksDir`, `devicesDir` and `policyRules`, in that order in [paths]. */
private fun judge(
    paths: List<Path>,
    out: PrintStream,
): Int {
    val runDir = paths[0]
    val summary = OfflineJudge(tasksDir = paths[1], devicesDir = paths[2], policyRules = paths[3]).judge(runDir)
    out.println("judged ${summary.runs.size} runs (${summary.invalid.size} invalid); summary in $runDir")
    return JUDGED
}

/** Every run was judged and the summary written. */
internal const val JUDGED: Int = 0

/** The run directory or the checkout's tasks, profiles or rules could not be used. */
internal const val BROKEN: Int = 1

/** The command line was not one [runCli] knows. */
internal const val USAGE: Int = 2

private const val JUDGE_ARGS = 5
