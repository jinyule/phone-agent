package dev.phoneagent.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register

/**
 * Fails unless a command of a job that `all-checks-passed` needs names every task in [checkRuns]
 * ([notRunByCi], [ciCommands]). CI runs the tasks its jobs list, not `check`, and only the jobs
 * `all-checks-passed` needs gate a merge: a verify task a convention adds to `check` gates a merge
 * only once such a job lists it too (docs/design/engineering-baseline.md §5).
 */
abstract class VerifyCiRunsChecksTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val workflow: RegularFileProperty

    /**
     * Paths of the verify tasks ([isVerifyTask]) that the `check` of each project of the build
     * depends on directly, set while the task graph is built by the dependency of
     * [ReadCiRunsChecksTask] ([verifyCiRunsChecks]); a plain value by the time the task runs. The
     * root project's `check` depends on this task, so a reading holds its path; without it, the
     * task fails rather than finding nothing missing.
     */
    @get:Input
    abstract val checkRuns: SetProperty<String>

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun verify() {
        val read = checkRuns.getOrElse(emptySet())
        if (path !in read) throw GradleException("$path: what check runs was not read; read: $read")
        val commands = ciCommands(workflow.get().asFile.readText())
        val missing = notRunByCi(read, commands.filter { it.gates })
        if (missing.isNotEmpty()) {
            throw GradleException(
                "$CI_WORKFLOW: no run command of a job $GATE_JOB needs names these tasks, which check runs:\n" +
                    missing.joinToString("\n") { "  $it" + ungated(it, commands) } +
                    "\nList each in a job that $GATE_JOB needs (engineering-baseline §5).",
            )
        }
        marker
            .get()
            .asFile
            .apply { parentFile.mkdirs() }
            .writeText("verified\n")
    }
}

/**
 * Has no action: its dependency reads what each project's `check` runs into
 * [VerifyCiRunsChecksTask.checkRuns] while the task graph is built, after all the wiring and before
 * any task runs; later, another project's tasks cannot be resolved.
 */
abstract class ReadCiRunsChecksTask : DefaultTask()

/** The workflow whose jobs gate a merge, relative to the root directory. */
internal const val CI_WORKFLOW = ".github/workflows/ci.yml"

/** The job of [CI_WORKFLOW] that is the required check: it passes when the jobs it needs do. */
internal const val GATE_JOB = "all-checks-passed"

/**
 * `verifyCiRunsChecks` (part of the root project's `check`, so itself one of the tasks it looks
 * for): CI runs every verify task that any project's `check` depends on directly.
 */
internal fun Project.verifyCiRunsChecks() {
    val build = this
    val verify =
        tasks.register<VerifyCiRunsChecksTask>("verifyCiRunsChecks") {
            description = "Fails unless a run command of $CI_WORKFLOW names every verify task check runs."
            group = "verification"
            workflow.set(layout.projectDirectory.file(CI_WORKFLOW))
            marker.set(layout.buildDirectory.file("ci-runs-checks/verified"))
        }
    tasks.named("check") { dependsOn(verify) }
    val read =
        tasks.register<ReadCiRunsChecksTask>("readCiRunsChecks") {
            description = "Reads the verify tasks check runs for verifyCiRunsChecks while the task graph is built."
            dependsOn(
                provider {
                    verify.get().checkRuns.set(build.allprojects.flatMap { it.verifyTasksOfCheck() })
                    emptyList<Task>()
                },
            )
        }
    verify.configure { dependsOn(read) }
}

/** Paths of the verify tasks ([isVerifyTask]) the project's `check` depends on directly. */
private fun Project.verifyTasksOfCheck(): List<String> {
    val check = tasks.findByName("check") ?: return emptyList()
    return check.taskDependencies
        .getDependencies(check)
        .filter { isVerifyTask(it.name) }
        .map { it.path }
}

/** Whether a task named [name] is a verify task: `verify…`, and also `koverVerify` and the like. */
internal fun isVerifyTask(name: String): Boolean = name.contains("verify", ignoreCase = true)

/** The [tasks] (paths) that none of [commands] runs ([CiCommand.runs]), sorted. */
internal fun notRunByCi(
    tasks: Set<String>,
    commands: List<CiCommand>,
): List<String> = tasks.filter { task -> commands.none { it.runs(task) } }.sorted()

/** For a [task] no gating command runs: the jobs [GATE_JOB] does not need that name it, if any. */
private fun ungated(
    task: String,
    commands: List<CiCommand>,
): String {
    val jobs = commands.filter { it.runs(task) }.map { "job ${it.job}" }.distinct()
    return if (jobs.isEmpty()) "" else " (named only in ${jobs.joinToString()}, which $GATE_JOB does not need)"
}

/**
 * The `run:` command of a step of [job], which gates a merge when [gates] ([GATE_JOB] needs the
 * job): the words it [names] and the tasks it tells Gradle to leave out ([excluded], each the word
 * after `-x` or `--exclude-task`), see [ciCommands].
 */
internal class CiCommand(
    val job: String,
    val gates: Boolean,
    private val names: Set<String>,
    private val excluded: Set<String>,
) {
    /**
     * Whether the command runs [task] (a path): it names the task by its path or by its bare name,
     * and leaves out neither. CI runs Gradle from the root directory, where a bare name selects the
     * task of that name in every project.
     */
    fun runs(task: String): Boolean {
        val either = listOf(task, task.substringAfterLast(':'))
        return either.any { it in names } && either.none { it in excluded }
    }
}

/**
 * The Gradle commands of the steps of the jobs of a GitHub Actions workflow [text];
 * [CiCommand.gates] for those of a job that [GATE_JOB]'s `needs:` names (`[a, b]`, `a`, or a list
 * of `- a`). Fails without a job [GATE_JOB] that needs some job. The workflow is read by
 * [YamlBlocks], which fails on what it does not read.
 *
 * A command is the `run` key of a step, not a key named run under `env:` or `with:`, nor a `run:`
 * line inside a block scalar. It is one command with all its lines (a block may set `args=(…)` and
 * then call `./gradlew "${args[@]}"`), and runs a task it names unless it also leaves it out
 * ([CiCommand.runs]). Its words leave out shell comments ([SHELL_COMMENT]) and are split at
 * whitespace, quotes, parentheses, `=` and shell operators, so `args=(:a:b` gives `:a:b`. A step
 * is left out when it has an `if:` or `continue-on-error:` key, or its job has
 * `continue-on-error:`; when no word of its run calls `gradlew`; and when it passes `--dry-run` or
 * `-m`, wherever in the block.
 *
 * What the words mean is not looked at further, so these still count as running a task they name:
 * an `echo` or other command beside a gradlew call in the same block, `|| true`, a bare name in a
 * command run under `-p`, `cd` or `working-directory:` (which selects one project's task, not every
 * project's), and a `${{ }}` expression.
 */
internal fun ciCommands(text: String): List<CiCommand> {
    val jobs = (YamlBlocks(text).read() as? Map<*, *>)?.get("jobs") as? Map<*, *> ?: emptyMap<Any, Any>()
    val gate = jobs[GATE_JOB] as? Map<*, *> ?: throw GradleException("$CI_WORKFLOW: no job $GATE_JOB")
    val needs = needed(gate["needs"]).ifEmpty { throw GradleException("$CI_WORKFLOW: $GATE_JOB needs no job") }
    return jobs.flatMap { (name, job) ->
        val steps = (job as? Map<*, *>)?.takeUnless { CONTINUE_ON_ERROR in it }?.get("steps") as? List<*>
        steps.orEmpty().mapNotNull { step ->
            val keys = step as? Map<*, *> ?: return@mapNotNull null
            val run = keys["run"] as? String
            if (run == null || NOT_ALWAYS_RUN.any { it in keys }) null else command("$name", "$name" in needs, run)
        }
    }
}

/** The jobs a `needs:` [value] names: `[a, b]`, `a`, or a list. */
private fun needed(value: Any?): Set<String> {
    val names =
        when (value) {
            is List<*> -> value.map { "$it" }
            is String -> value.removePrefix("[").removeSuffix("]").split(',')
            else -> emptyList()
        }
    return names.map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }.toSet()
}

/** The command of [run], the `run:` of a step of [job] ([ciCommands]). */
private fun command(
    job: String,
    gates: Boolean,
    run: String,
): CiCommand? {
    val words =
        run
            .lines()
            .flatMap { it.replace(SHELL_COMMENT, "").split(WORD_BREAK) }
            .filter { it.isNotEmpty() }
    if (words.none { it.endsWith("gradlew") } || words.any { it in DRY_RUN }) return null
    val names = mutableSetOf<String>()
    val excluded = mutableSetOf<String>()
    var exclude = false
    for (word in words) {
        if (word !in EXCLUDE_TASK) (if (exclude) excluded else names).add(word)
        exclude = word in EXCLUDE_TASK
    }
    return CiCommand(job, gates, names, excluded)
}

/**
 * The block structure of a YAML [text], as much of YAML as a workflow uses: a mapping
 * (`key: value`) reads as a Map, a sequence (`- item`, also `- key: value` items) as a List, and
 * any other value as its text. A plain scalar may go on over deeper lines and loses a ` #` comment;
 * a quoted one keeps its quotes and any `#`. A block scalar (`|` or `>`, maybe with a chomping
 * `-`/`+` and an indentation digit) is its lines as they are, up to the first line that is not
 * blank and is indented no deeper than its key. A one-line flow collection (`[a, b]`, `{a: b}`)
 * stays text. Fails, naming the line, on what it does not read: anchors and aliases (`&a`, `*a`),
 * merge keys (`<<:`), tags (`!!str`), document markers (`---`, `...`), a flow collection over
 * several lines, indentation with a tab, and a line it cannot place.
 */
internal class YamlBlocks(
    text: String,
) {
    private val lines = text.lines().toMutableList()
    private var next = 0

    fun read(): Any? {
        val root = indent()?.let { node(it, -1) }
        if (indent() != null) fail("cannot place '${lines[next].trim()}'")
        return root
    }

    private fun fail(why: String): Nothing = throw GradleException("$CI_WORKFLOW:${next + 1}: $why")

    /** The indentation of the next line that is not blank or a comment, moving to it; null at the end. */
    private fun indent(): Int? {
        while (next < lines.size && lines[next].trim().let { it.isEmpty() || it.startsWith('#') }) next++
        val line = lines.getOrNull(next) ?: return null
        if (line.trim() == "---" || line.trim() == "...") fail("a document marker; one document only")
        if ('\t' in line.takeWhile { it.isWhitespace() }) fail("indented with a tab")
        return line.indentation()
    }

    /** The node that starts at the next line, indented [at], inside a node indented [parent]. */
    private fun node(
        at: Int,
        parent: Int,
    ): Any? {
        val line = supported(lines[next].trim())
        return when {
            ITEM.matches(line) -> sequence(at)
            KEY.matches(line) -> mapping(at)
            else -> scalar(lines[next++].trim(), parent)
        }
    }

    private fun mapping(at: Int): Map<String, Any?> =
        buildMap {
            while (indent() == at) {
                val key = KEY.matchEntire(lines[next].trim()) ?: break
                val name = key.groupValues[1].trim('"', '\'')
                if (name == "<<") fail("a merge key")
                val rest = supported(key.groupValues[2])
                next++
                put(name, value(at, rest))
            }
        }

    private fun sequence(at: Int): List<Any?> =
        buildList {
            while (indent() == at) {
                val item = ITEM.matchEntire(lines[next].trim()) ?: break
                val content = item.groupValues[1].takeUnless { it.startsWith('#') }.orEmpty()
                if (content.isEmpty()) {
                    next++
                    add(indent()?.takeIf { it > at }?.let { node(it, at) })
                } else {
                    // The item's content as a line of its own, indented where it starts.
                    val column = lines[next].trimEnd().length - content.length
                    lines[next] = " ".repeat(column) + content
                    add(node(column, at))
                }
            }
        }

    /** The value of a key indented [at], whose line goes on with [rest]. */
    private fun value(
        at: Int,
        rest: String,
    ): Any? {
        if (rest.startsWith('|') || rest.startsWith('>')) return block(at)
        if (rest.isNotEmpty() && !rest.startsWith('#')) return scalar(rest, at)
        val below = indent() ?: return null
        return when {
            below > at -> node(below, at)
            below == at && ITEM.matches(lines[next].trim()) -> sequence(at)
            else -> null
        }
    }

    /** [text], the start of a node, unless it is one this does not read. */
    private fun supported(text: String): String {
        when {
            text.firstOrNull() in NODE_PROPERTIES -> fail("an anchor, alias or tag '$text'")

            text.firstOrNull() in BLOCK_INDICATORS &&
                !BLOCK_HEADER.matches(
                    text,
                )
            -> fail("a block scalar header '$text'")

            text.startsWith('[') && !plain(text).endsWith(']') -> fail("a flow sequence over several lines")

            text.startsWith('{') && !plain(text).endsWith('}') -> fail("a flow mapping over several lines")
        }
        return text
    }

    /** A scalar: [first], and the lines after it indented deeper than [parent]. */
    private fun scalar(
        first: String,
        parent: Int,
    ): String {
        val quoted = first.startsWith('"') || first.startsWith('\'')
        val text = mutableListOf(first)
        while ((indent() ?: -1) > parent) text += lines[next++].trim()
        return text.joinToString("\n") { if (quoted) it else plain(it) }
    }

    /** A block scalar's lines: those after the key, indented [at], that are blank or deeper. */
    private fun block(at: Int): String =
        buildString {
            while (next < lines.size && (lines[next].isBlank() || lines[next].indentation() > at)) {
                append(lines[next++]).append('\n')
            }
        }

    /** A plain scalar's line without its comment. */
    private fun plain(line: String): String = line.replace(YAML_COMMENT, "")
}

private fun String.indentation(): Int = length - trimStart().length

/** A mapping's `key:`, maybe with a value (group 2); not a sequence item, a comment or a flow collection. */
private val KEY = Regex("""(?!-(?:\s|$))([^\s#{\[][^:]*?):(?:\s+(.*))?""")

/** A sequence item, `-` and maybe its content (group 1). */
private val ITEM = Regex("""-(?:\s+(.*))?""")

/** A block scalar's header: `|` or `>`, a chomping indicator and an indentation digit, a comment. */
private val BLOCK_HEADER = Regex("""[|>](?:[1-9][-+]?|[-+][1-9]?)?(?:\s+#.*)?""")

/** What starts an anchor (`&`), an alias (`*`) or a tag (`!`). */
private val NODE_PROPERTIES = setOf('&', '*', '!')

private val BLOCK_INDICATORS = setOf('|', '>')

/** A YAML comment in a plain scalar: ` #` to the end of the line. */
private val YAML_COMMENT = Regex("""\s+#.*|^#.*""")

/**
 * A shell comment: `#` at the start of a word, after a blank or an operator (`;`, `&`, `|`, `(`,
 * `)`), to the end of the line. Quotes are not looked at: a `#` after a blank inside quotes ends the
 * words too.
 */
private val SHELL_COMMENT = Regex("""(^|[\s;&|()])#.*""")

private val WORD_BREAK = Regex("""[\s"'()=;&|<>]+""")

/** Gradle's options whose value is a task it leaves out. */
private val EXCLUDE_TASK = setOf("-x", "--exclude-task")

/** Gradle's options that only list the tasks it would run. */
private val DRY_RUN = setOf("-m", "--dry-run")

private const val CONTINUE_ON_ERROR = "continue-on-error"

/** A step's keys under which its run may be skipped or fail without failing the job. */
private val NOT_ALWAYS_RUN = setOf("if", CONTINUE_ON_ERROR)
