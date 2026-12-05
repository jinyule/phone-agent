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
 * Fails unless a `run:` command of the CI workflow ([workflow]) names every task in [checkRuns]
 * ([notRunByCi]). CI runs the tasks its jobs list, not `check`: a verify task a convention adds to
 * `check` gates a merge only once a job lists it too (docs/design/engineering-baseline.md §5).
 * Which job lists it, and whether `all-checks-passed` needs that job, is not looked at.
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
        val missing = notRunByCi(read, ciRunWords(workflow.get().asFile.readText()))
        if (missing.isNotEmpty()) {
            throw GradleException(
                "$CI_WORKFLOW: no run command names these tasks, which check runs:\n" +
                    missing.joinToString("\n") { "  $it" } +
                    "\nList each in a job that all-checks-passed needs (engineering-baseline §5).",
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

/**
 * The [tasks] (paths) that none of [words] names, sorted. A task is named by its path, or by its
 * bare name: CI runs Gradle from the root directory, where a bare name selects the task of that
 * name in every project.
 */
internal fun notRunByCi(
    tasks: Set<String>,
    words: Set<String>,
): List<String> = tasks.filter { it !in words && it.substringAfterLast(':') !in words }.sorted()

/**
 * The words of the `run:` commands of a GitHub Actions workflow [text]: a one-line `run:`, or a
 * block (`run: |`) up to the first line that is not blank and is indented no deeper than `run`.
 * Shell comments are left out, as is the word after `-x` or `--exclude-task`, a task Gradle leaves
 * out. Words are split at whitespace, quotes, parentheses, `=` and shell operators, so
 * `args=(:a:b` gives `:a:b`. Step names and other keys are not commands.
 */
internal fun ciRunWords(text: String): Set<String> {
    val lines = text.lines()
    val commands = mutableListOf<String>()
    var next = 0
    while (next < lines.size) {
        val run = RUN_KEY.matchEntire(lines[next++]) ?: continue
        val indent = run.groupValues[1].length
        val value = run.groupValues[2]
        if (value.startsWith('|') || value.startsWith('>')) {
            while (next < lines.size && (lines[next].isBlank() || lines[next].indentation() > indent)) {
                commands += lines[next++]
            }
        } else {
            commands += value
        }
    }
    return commandWords(commands.map { it.replace(SHELL_COMMENT, "") })
}

/** The words of [commands] but each excluded task ([ciRunWords]). */
private fun commandWords(commands: List<String>): Set<String> {
    val words = commands.flatMap { it.split(WORD_BREAK) }.filter { it.isNotEmpty() }
    return buildSet {
        var excluded = false
        for (word in words) {
            if (!excluded && word !in EXCLUDE_TASK) add(word)
            excluded = word in EXCLUDE_TASK
        }
    }
}

private fun String.indentation(): Int = length - trimStart().length

/** A `run:` key, after its indentation and maybe a list item's `- `; group 2 is the value. */
private val RUN_KEY = Regex("""(\s*(?:-\s+)?)run:\s*(.*)""")

/** A shell comment: `#` at the start of a word, to the end of the line. */
private val SHELL_COMMENT = Regex("""(^|\s)#.*""")

private val WORD_BREAK = Regex("""[\s"'()=;&|<>]+""")

/** Gradle's options whose value is a task it leaves out. */
private val EXCLUDE_TASK = setOf("-x", "--exclude-task")
