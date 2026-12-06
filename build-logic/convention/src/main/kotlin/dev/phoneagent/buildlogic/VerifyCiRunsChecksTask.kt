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
 * The `run:` command [text] of a step of [job], which gates a merge when [gates] ([GATE_JOB] needs
 * the job): the words it [names] and the tasks it tells Gradle to leave out ([excluded]: the word
 * after `-x` or `--exclude-task`, or after `-x` in the same word; a relative path from the root),
 * see [ciCommands]. Every word of the run is read so, not only those of a gradlew call: an `-x`
 * given to another command (`tar -xf`, `set -xv`) counts as leaving a task out too, and may fail
 * the check ([runs]).
 */
internal class CiCommand(
    val job: String,
    val gates: Boolean,
    private val text: String,
    private val names: Set<String>,
    private val excluded: Set<String>,
) {
    /**
     * Whether the command runs [task] (a path): it names the task by its path or by its bare name,
     * and leaves out neither. CI runs Gradle from the root directory, where a bare name selects the
     * task of that name in every project. Fails when it names the task and leaves out something
     * else Gradle may take for it, an abbreviation or a different case ([mayStandFor]).
     */
    fun runs(task: String): Boolean {
        val either = listOf(task, task.substringAfterLast(':'))
        if (either.none { it in names }) return false
        val loose = excluded.firstOrNull { it !in either && mayStandFor(it, task) }
        if (loose != null) {
            throw GradleException(
                "$CI_WORKFLOW: a command of job $job leaves out '$loose', which Gradle may take for $task; " +
                    "write the path or the name of a task it leaves out in full " +
                    "(any -x of the run counts, also one given to another command than gradlew):\n${text.trimEnd()}",
            )
        }
        return either.none { it in excluded }
    }
}

/**
 * Whether Gradle may select [task] (a path) by [left] (a path from the root, or a bare name): each
 * part of it, without its `-`, could be an abbreviation of the task's part. Gradle reads
 * abbreviations by camel case, kebab case, prefix and case; each of those keeps the first letter and
 * the order of the letters, which is all this looks at, so it may say yes where Gradle says no.
 */
private fun mayStandFor(
    left: String,
    task: String,
): Boolean {
    if (!left.startsWith(':')) return lettersInOrder(left, task.substringAfterLast(':'))
    val parts = left.split(':').drop(1)
    val of = task.split(':').drop(1)
    return parts.size == of.size && parts.zip(of).all { (part, name) -> lettersInOrder(part, name) }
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
 * ([CiCommand.runs]). Its words leave out shell comments ([SHELL_COMMENT]) and Gradle's property
 * options with their values ([PROPERTY_OPTION]), go on over a line that ends with a backslash in
 * the same word (`-\` and then `x` give `-x`), and are split at whitespace, quotes, parentheses,
 * shell operators and `=`, so `args=(:a:b` gives `:a:b`.
 *
 * Left out, as they may not run a task or may fail without failing the job: a step with an `if:`,
 * `continue-on-error:` or `shell:` key; every step of a job with an `if:` or `continue-on-error:`
 * key or a `defaults: run: shell:`, and of every job under a workflow's `defaults: run: shell:`; a
 * step whose run calls no `gradlew`, as the first word of a line or after `;`, `&&`, `||`, `|`,
 * `then` or `do` (maybe after `bash`, `sh` or variable assignments, but not assigned itself, as in
 * `GRADLE=./gradlew`); and a step that passes an option with which Gradle runs no task
 * ([NO_TASKS]), wherever in the block.
 *
 * What the words mean is not looked at further. This check is there so that a verify task is not
 * left out of CI by mistake, not to see through every way a run could avoid one, so these, among
 * others, still count as running a task they name: an `echo` or other command beside a gradlew call
 * in the same block, a gradlew call after an operator, `then` or `do` inside quotes, a pipe into
 * `tee` (no pipefail in GitHub's default shell), a call put in the background with `&`, an
 * `exit 0`, `set +e` or `|| true`, a heredoc or a function that is never called, a bare name in a
 * command run under `-p`, `cd` or `working-directory:` (which selects one project's task, not every
 * project's), a `${{ }}` expression, a ` #` inside quotes, read as a comment there too
 * ([SHELL_COMMENT]): it hides an `-x` after it on its line, and leaves its quote open for the
 * property options after it; a line that starts with `#` after one that ends with a backslash
 * inside a word (`-Pa=\` and then `# -x :a:b`), which the shell joins into that word but this reads
 * as a comment, as comments are left out before lines are joined; empty quotes next to a property
 * option (`""-Pa=b`, `-P"" a=b`) or a backslash before it outside quotes (`\-Pa=b`), which the
 * shell leaves out of the word but this does not; and a `\'` inside `$'…'`, or a quote inside
 * `$( )` or backquotes, which this does not read apart from the others, so the quotes after it
 * pair up wrong.
 */
internal fun ciCommands(text: String): List<CiCommand> {
    val workflow = YamlBlocks(text).read() as? Map<*, *>
    val jobs = workflow?.get("jobs") as? Map<*, *> ?: emptyMap<Any, Any>()
    val gate = jobs[GATE_JOB] as? Map<*, *> ?: throw GradleException("$CI_WORKFLOW: no job $GATE_JOB")
    val needs = needed(gate["needs"]).ifEmpty { throw GradleException("$CI_WORKFLOW: $GATE_JOB needs no job") }
    if (setsShell(workflow)) return emptyList()
    return jobs.flatMap { (name, job) ->
        val always = (job as? Map<*, *>)?.takeUnless { keys -> NOT_ALWAYS_RUN.any { it in keys } || setsShell(keys) }
        (always?.get("steps") as? List<*>).orEmpty().mapNotNull { step ->
            val keys = step as? Map<*, *> ?: return@mapNotNull null
            val run = (keys["run"] as? String)?.let(::unquoted)
            if (run == null || STEP_LEFT_OUT_BY.any { it in keys }) null else command("$name", "$name" in needs, run)
        }
    }
}

/** Whether the workflow's or a job's [keys] set a shell for every run (`defaults: run: shell:`). */
private fun setsShell(keys: Map<*, *>?): Boolean {
    val run = (keys?.get("defaults") as? Map<*, *>)?.get("run") as? Map<*, *>
    return run?.contains(SHELL) == true
}

/**
 * The jobs a `needs:` [value] names: each item of a flow sequence (`[a, b]`) or a list, or the one
 * job a scalar names, commas and all; quotes around a name are left out.
 */
private fun needed(value: Any?): Set<String> {
    val names =
        when {
            value is List<*> -> value.map { "$it" }
            value is String && value.startsWith('[') -> value.removePrefix("[").removeSuffix("]").split(',')
            else -> listOfNotNull(value as? String)
        }
    return names.map { unquoted(it.trim()) }.filter { it.isNotEmpty() }.toSet()
}

/**
 * The value of a scalar [text] that [YamlBlocks] read: without the quotes around it, if a pair stands
 * there, and between single quotes with each `''` read as one quote, as YAML reads it.
 */
private fun unquoted(text: String): String {
    val single = text.removeSurrounding(SINGLE_QUOTE)
    if (single == text) return text.removeSurrounding("\"")
    return single.replace("''", SINGLE_QUOTE)
}

/** The command of [run], the `run:` of a step of [job] ([ciCommands]). */
private fun command(
    job: String,
    gates: Boolean,
    run: String,
): CiCommand? {
    val lines =
        run
            .lines()
            .joinToString("\n") { it.replace(SHELL_COMMENT, "") }
            .replace(CONTINUED_LINE, "")
    val words =
        withoutPropertyOptions(lines)
            .split(WORD_BREAK)
            .flatMap { it.split('=') }
            .filter { it.isNotEmpty() }
    if (!GRADLEW_CALL.containsMatchIn(lines) || words.any { it in NO_TASKS }) return null
    val names = mutableSetOf<String>()
    val excluded = mutableSetOf<String>()
    var exclude = false
    for (word in words) {
        when {
            word in EXCLUDE_TASK -> Unit
            exclude -> excluded += fromRoot(word)
            word.startsWith("-x") -> excluded += fromRoot(word.removePrefix("-x"))
            else -> names += word
        }
        exclude = word in EXCLUDE_TASK
    }
    return CiCommand(job, gates, run, names, excluded)
}

/** [task] as a path from the root when it is a relative path (`a:b`); otherwise as it is. */
private fun fromRoot(task: String): String = if (':' in task && !task.startsWith(':')) ":$task" else task

/** Whether the letters of [part], but `-`, stand in [name] in order, the first one first, in any case. */
private fun lettersInOrder(
    part: String,
    name: String,
): Boolean {
    val letters = part.filter { it != '-' }.lowercase()
    val rest = name.lowercase()
    var at = 0
    for (letter in rest) if (at < letters.length && letter == letters[at]) at++
    return letters.isNotEmpty() && letters[0] == rest.firstOrNull() && at == letters.length
}

/**
 * A backslash at the end of a line: the shell leaves it out with the line break, so the next line
 * goes on with the same word.
 */
private val CONTINUED_LINE = Regex("\\\\\n")

/**
 * A shell comment: `#` at the start of a word, after a blank or an operator (`;`, `&`, `|`, `(`,
 * `)`), to the end of the line. Quotes are not looked at: a `#` after a blank inside quotes ends the
 * words too.
 */
private val SHELL_COMMENT = Regex("""(^|[\s;&|()])#.*""")

private val WORD_BREAK = Regex("""[\s"'();&|<>]+""")

/** [lines] without Gradle's property options and their values ([PROPERTY_OPTION], group 1). */
private fun withoutPropertyOptions(lines: String): String =
    PROPERTY_OPTION.replace(lines) { if (it.groups[1] != null) " " else it.value }

/** Gradle's options that set a property: `-P`, `-D`, `--project-prop`, `--system-prop`. */
private const val OPTION = """(?:-[PD]|--(?:project|system)-prop)"""

/** What double quotes hold in the shell: anything but a quote or a backslash, or a backslash and the next character. */
private const val IN_DOUBLE_QUOTES = """(?:[^"\\]|\\.)*"""

/** A piece of a shell word: a character that does not end the word, an escaped character, or quoted text. */
private const val WORD_PART = """(?:\\.|[^\s"'\\;&|()<>]|"$IN_DOUBLE_QUOTES"|'[^']*')"""

/**
 * Group 1: a Gradle property option ([OPTION]) at the start of a word, and its value, as the shell
 * gives them. A word that starts with an option unquoted, or with only the option in quotes, has its
 * value in the same word, after `=` or as the next word; a word that starts with a quote and an
 * option has its value up to that quote's end (and what follows it in the word). Otherwise, quoted
 * text or an escaped character, which is matched whole so that an option inside it or a quote that
 * closes it or is escaped is not taken for one. A property may hold a task's name without running it.
 */
private val PROPERTY_OPTION =
    Regex(
        """(?<![^\s;&|()])((?:"$OPTION"|'$OPTION'|$OPTION)(?:=|\s+)?$WORD_PART+""" +
            """|"$OPTION$IN_DOUBLE_QUOTES"$WORD_PART*|'$OPTION[^']*'$WORD_PART*)""" +
            """|"$IN_DOUBLE_QUOTES"|'[^']*'|\\.""",
    )

/**
 * A call of `gradlew` as the first word of a line or of a command after `;`, `&&`, `||`, `|`,
 * `then` or `do`, maybe after `bash`, `sh` or variable assignments; not a `gradlew` assigned to a
 * variable.
 */
private val GRADLEW_CALL =
    Regex(
        """(?:^|[;&|]|\b(?:then|do)\b)\s*(?:[A-Za-z_]\w*=\S*\s+)*(?:(?:bash|sh)\s+)?""" +
            """[^\s;&|()"'=]*gradlew(?=[\s;&|)]|$)""",
        RegexOption.MULTILINE,
    )

/** Gradle's options whose value is a task it leaves out. */
private val EXCLUDE_TASK = setOf("-x", "--exclude-task")

/**
 * Gradle's options with which it runs no task: it only lists the tasks it would run or their graph,
 * shows its help or version, or stops or lists its daemons.
 */
private val NO_TASKS =
    setOf("-m", "--dry-run", "--task-graph", "-h", "-?", "--help", "-v", "--version", "--stop", "--status")

private const val SINGLE_QUOTE = "'"

private const val CONTINUE_ON_ERROR = "continue-on-error"

/** A step's or a job's keys under which its runs may be skipped or fail without failing the job. */
private val NOT_ALWAYS_RUN = setOf("if", CONTINUE_ON_ERROR)

/** The key of a step, or of `defaults: run:`, that runs its commands with another shell than GitHub's default. */
private const val SHELL = "shell"

/** A step's keys under which its run may be skipped, fail without failing the job, or run in another shell. */
private val STEP_LEFT_OUT_BY = NOT_ALWAYS_RUN + SHELL
