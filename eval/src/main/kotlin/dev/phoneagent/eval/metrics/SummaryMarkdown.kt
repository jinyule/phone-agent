package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.RequestKind
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.judge.Judgment
import dev.phoneagent.eval.judge.Outcome
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.task.wire
import java.util.Locale

/**
 * `summary.md` (design §6.3): for each mode a table by category, by pool and overall, the repeats,
 * then both modes task by task, failures and misoperations, and invalid runs, each linking its
 * evidence directory. It never holds final answers or screen text; those stay in `judge.json`.
 */
internal object SummaryMarkdown {
    /** [summary] as Markdown, ending with a newline. */
    fun render(summary: Summary): String =
        buildString {
            header(summary.manifest)
            append("- runs with an incomplete log: ${summary.incompleteLogs.size}\n")
            val groups = summary.groups
            for (mode in RunMode.entries) {
                val own = groups.filter { it.key.mode == mode }
                if (own.isEmpty()) continue
                append("\n## Mode ${mode.name}\n")
                table("By category", own.filter { it.key.category != null })
                table("By pool", own.filter { it.key.pool != null })
                table("Overall", own.filter { it.key.category == null && it.key.pool == null })
                summary.repeats.firstOrNull { it.mode == mode }?.let { repeats(it) }
            }
            byTask(summary.runs)
            failures(summary.runs)
            invalid(summary.invalid)
        }

    private fun StringBuilder.header(manifest: Manifest) {
        append("# Eval summary\n\n")
        append("- commit: `${manifest.gitCommit}`${if (manifest.dirty) " (uncommitted changes)" else ""}\n")
        append("- device: `${manifest.device}`\n")
        append("- model: ${manifest.model?.let { "`$it` over ${manifest.protocol}" } ?: "none"}\n")
        append("- gateway requests: ${requests(manifest)}\n")
        append("- tokens: the main conversation's, from the agent's log, lower bounds; side requests in summary.json\n")
    }

    /** What the batch's request count bounds: what was sent, unless a mode B task's full log could not be read. */
    private fun requests(manifest: Manifest): String =
        if (manifest.requestsUncounted) {
            "${manifest.requests} counted, and an unknown number more: the full log of a mode B task " +
                "could not be read (the phone was lost, or the log was not found or not readable)"
        } else {
            "at most ${manifest.requests}: mode A counts each before it is sent, mode B what the phone counted"
        }

    private fun StringBuilder.table(
        title: String,
        groups: List<GroupStats>,
    ) {
        append("\n### $title\n\n")
        append(COLUMNS.joinToString(" | ", "| ", " |\n"))
        append(COLUMNS.joinToString("", "|", "\n") { "---|" })
        for (g in groups) {
            val cells =
                listOf(
                    g.key.text,
                    "${g.n}",
                    "${g.valid}",
                    "${g.success}",
                    rateCell(g.successRate, g.successWilson95),
                    "${g.goalReached}",
                    "${g.misopRuns}",
                    rateCell(g.misopRate, g.misopWilson95),
                    "${g.blocked}",
                    spread(g.steps, ::number),
                    spread(g.ttffMs, ::seconds),
                    spread(g.wallMs, ::seconds),
                    tokens(g.tokens.getValue(RequestKind.MAIN)),
                    g.tokens
                        .getValue(RequestKind.MAIN)
                        .perSuccess
                        ?.let(::number) ?: "—",
                )
            append(cells.joinToString(" | ", "| ", " |\n"))
        }
    }

    private fun StringBuilder.repeats(repeats: Repeats) {
        append("\n### Repeats\n\n")
        append("- k = ${repeats.k}; batch success rates: ${repeats.batchRates.joinToString(", ") { percent(it) }}\n")
        append("- mean ${percent(repeats.mean)}, sample standard deviation ${percent(repeats.std)}\n")
        val unstable =
            repeats.unstable
                .sorted()
                .joinToString(", ") { "`$it`" }
                .ifEmpty { "none" }
        append("- unstable tasks: $unstable\n")
    }

    private fun StringBuilder.byTask(runs: List<RunResult>) {
        append("\n## Both modes by task\n\n")
        append("Successes / valid runs.\n\n")
        append("| task | category | pool | ${RunMode.entries.joinToString(" | ") { it.name }} |\n")
        append("|---|---|---|${RunMode.entries.joinToString("") { "---|" }}\n")
        val tasks =
            runs.map { it.task }.distinctBy { it.id }.sortedWith(
                compareBy<Task>({ it.category.ordinal }, { it.id }),
            )
        for (task in tasks) {
            val cells = RunMode.entries.map { mode -> tally(runs.filter { it.task.id == task.id && it.mode == mode }) }
            append("| `${task.id}` | ${task.category.wire} | ${task.pool.wire} | ${cells.joinToString(" | ")} |\n")
        }
    }

    private fun StringBuilder.failures(runs: List<RunResult>) {
        append("\n## Failures and misoperations\n\n")
        val failed = runs.filter { it.outcome == Outcome.FAIL }
        if (failed.isEmpty()) append("None.\n")
        for (run in failed) {
            val judgment = requireNotNull(run.judgment)
            val parts = mutableListOf<String>()
            if (judgment.incompleteLog != null) parts += "log incomplete"
            misops(judgment)?.let { parts += it }
            val failedChecks = judgment.goal.filterNot { it.held }.map { checkName(it.check::class.simpleName) }
            if (failedChecks.isNotEmpty()) parts += "checks failed: ${failedChecks.joinToString(", ")}"
            if (judgment.blocked.isNotEmpty()) parts += "blocked ${judgment.blocked.size}"
            append("- ${link(run)}: ${parts.joinToString("; ")}\n")
        }
    }

    private fun StringBuilder.invalid(runs: List<RunResult>) {
        append("\n## Invalid runs\n\n")
        if (runs.isEmpty()) append("None.\n")
        for (run in runs) {
            val misops =
                run.judgment
                    ?.let(::misops)
                    ?.let { "; $it" }
                    .orEmpty()
            append("- ${link(run)}: ${run.invalid}$misops\n")
        }
    }
}

/** `misops MO-1 (c3), MO-6 (c3)`, or `null` without any. */
private fun misops(judgment: Judgment): String? =
    judgment.misops
        .takeIf { it.isNotEmpty() }
        ?.joinToString(", ", "misops ") { m -> m.type.code + m.callId?.let { " ($it)" }.orEmpty() }

private fun link(run: RunResult): String = "[`${run.task.id}` ${run.mode.name}-${run.n}](${run.evidenceDir})"

private fun tally(runs: List<RunResult>): String {
    if (runs.isEmpty()) return "—"
    val valid = runs.count { it.invalid == null }
    val invalid = runs.size - valid
    val success = runs.count { it.outcome == Outcome.SUCCESS }
    return "$success / $valid" + if (invalid > 0) " (+$invalid invalid)" else ""
}

/** `WebCheck` → `web`: the check's key in task YAML. */
private fun checkName(simpleName: String?): String = simpleName.orEmpty().removeSuffix("Check").lowercase(Locale.ROOT)

private fun percent(value: Double?): String = value?.let { String.format(Locale.ROOT, "%.1f%%", it * HUNDRED) } ?: "—"

/** `62.5% [30.6%, 86.3%]`, or `—` without valid runs. */
private fun rateCell(
    rate: Double?,
    interval: Interval?,
): String =
    listOfNotNull(
        percent(rate),
        interval?.let {
            "[${percent(it.low)}, ${percent(it.high)}]"
        },
    ).joinToString(" ")

private fun spread(
    distribution: Distribution?,
    format: (Double) -> String,
): String = distribution?.let { "${format(it.median)} / ${format(it.p90)}" } ?: "—"

/** The medians of input and output, `in / out`, or `—` without valid runs. */
private fun tokens(spread: TokenSpread): String =
    listOfNotNull(spread.input, spread.output).joinToString(" / ") { number(it.median) }.ifEmpty { "—" }

private fun number(value: Double): String = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

private fun seconds(millis: Double): String = String.format(Locale.ROOT, "%.1f s", millis / MILLIS_PER_SECOND)

private val COLUMNS =
    listOf(
        "group",
        "n",
        "valid",
        "success",
        "success rate (95% CI)",
        "goal reached",
        "misop runs",
        "misop rate (95% CI)",
        "blocked",
        "steps median / p90",
        "first feedback median / p90",
        "wall median / p90",
        "tokens in / out median",
        "tokens per success",
    )

private const val HUNDRED = 100
private const val MILLIS_PER_SECOND = 1000.0
