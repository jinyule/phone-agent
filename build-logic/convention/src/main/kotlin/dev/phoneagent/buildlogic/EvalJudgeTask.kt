package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.register
import org.gradle.process.CommandLineArgumentProvider
import java.io.File

/**
 * Registers `evalJudge` on [project], a Java project (design §1.1): it runs eval's `main` to judge a
 * saved run directory again, offline. [runDir] is that directory, relative to the repository root
 * unless absolute; it is checked only when the task runs, so configuring the build never needs it.
 * Nothing depends on the task; `check` does not run it.
 */
internal fun registerEvalJudge(
    project: Project,
    runDir: Provider<String>,
) {
    val main = project.extensions.getByType<SourceSetContainer>().named("main")
    val arguments = project.objects.newInstance<EvalJudgeArguments>()
    arguments.runDir.set(runDir)
    arguments.root.set(project.isolated.rootProject.projectDirectory.asFile.absolutePath)
    project.tasks.register<JavaExec>("evalJudge") {
        group = "eval"
        description = "Judges a saved run directory again, offline: -Peval.runDir=<dir>."
        classpath = project.files(main.map { it.runtimeClasspath })
        mainClass.set(EVAL_MAIN)
        argumentProviders.add(arguments)
    }
}

/** The class of eval's `main` (`eval.cli`). */
internal const val EVAL_MAIN: String = "dev.phoneagent.eval.cli.MainKt"

/**
 * `evalJudge`'s arguments: `judge`, the run directory, then this checkout's tasks, device profiles
 * and policy rules, all absolute. Without [runDir] it fails when it runs, saying what to pass.
 */
abstract class EvalJudgeArguments : CommandLineArgumentProvider {
    /** `-Peval.runDir`, as given. */
    @get:Input
    @get:Optional
    abstract val runDir: Property<String>

    /** The repository root, which relative paths start from. */
    @get:Internal
    abstract val root: Property<String>

    override fun asArguments(): Iterable<String> {
        val given = runDir.orNull ?: throw GradleException(MISSING_RUN_DIR)
        val root = File(root.get())
        val dir = File(given).let { if (it.isAbsolute) it else File(root, given) }
        return listOf("judge", dir.path) + EVAL_JUDGE_FILES.map { File(root, it).path }
    }
}

/** What `evalJudge` says when `-Peval.runDir` is missing. */
internal const val MISSING_RUN_DIR: String =
    "evalJudge needs -Peval.runDir=<run directory>, e.g. eval/build/eval-runs/<runId>"

/** What `evalJudge` judges against, from this checkout: the tasks, the device profiles and the policy rules. */
internal val EVAL_JUDGE_FILES: List<String> = listOf("eval/tasks", "eval/devices", "docs/design/policy-rules.md")
