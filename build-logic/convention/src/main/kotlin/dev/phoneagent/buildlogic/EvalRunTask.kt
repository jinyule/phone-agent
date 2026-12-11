package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.kotlin.dsl.register
import org.gradle.process.CommandLineArgumentProvider
import java.io.File

/**
 * Registers `evalRun` and `evalProbe` on [project], a Java project: they run
 * eval's `main` to run a live batch of tasks on a device (`run`), or to probe the device with the
 * tasks without the model gateway (`probe`). [given] are the `-Peval.*` values; the
 * checkout gives the rest ([EvalRunArguments]), with [commit] and [dirty] read from its git only
 * when a task runs, so configuring the build never needs git, a device or a value. eval checks the
 * values when it starts. The gateway's key is read by eval from the environment, never from a
 * property: properties show in Gradle's logs. Nothing depends on either task; `check` runs neither.
 */
internal fun registerEvalRun(
    project: Project,
    given: Provider<Map<String, String>>,
    commit: Provider<String>,
    dirty: Provider<Boolean>,
) {
    val main = project.extensions.getByType<SourceSetContainer>().named("main")
    val root = project.isolated.rootProject.projectDirectory.asFile
    for ((name, command) in listOf("evalRun" to "run", "evalProbe" to "probe")) {
        val arguments = project.objects.newInstance<EvalRunArguments>()
        arguments.command.set(command)
        arguments.given.set(given)
        arguments.root.set(root.absolutePath)
        arguments.commit.set(commit)
        arguments.dirty.set(dirty)
        project.tasks.register<JavaExec>(name) {
            group = "eval"
            description = EVAL_LIVE_DESCRIPTIONS.getValue(name)
            classpath = project.files(main.map { it.runtimeClasspath })
            mainClass.set(EVAL_MAIN)
            argumentProviders.add(arguments)
            // A relative -Peval.apk or -Peval.adb starts at the repository root, as the checkout's paths do.
            workingDir = root
            // Never up to date: each is a new batch on the device.
            outputs.upToDateWhen { false }
        }
    }
}

/** What `evalRun` and `evalProbe` say they do. */
internal val EVAL_LIVE_DESCRIPTIONS: Map<String, String> =
    mapOf(
        "evalRun" to "Runs tasks on a device through the model gateway: -Peval.device, -Peval.maxRequests, ...",
        "evalProbe" to "Probes a device with tasks, without the model gateway: -Peval.device, -Peval.tasks, ...",
    )

/**
 * The arguments of `evalRun` or `evalProbe`: the [command], then each `-Peval.*` value as
 * `eval.<name>=<value>` in name order, then the checkout's: its tasks, device profiles, policy
 * rules and task files, where runs are written, its commit and whether it has changes, all paths
 * absolute. A value the checkout gives may not be passed.
 */
abstract class EvalRunArguments : CommandLineArgumentProvider {
    /** eval's command: `run` or `probe`. */
    @get:Internal
    abstract val command: Property<String>

    /** The `-Peval.*` values, by their full name. */
    @get:Internal
    abstract val given: MapProperty<String, String>

    /** The repository root, which relative paths start from. */
    @get:Internal
    abstract val root: Property<String>

    /** The checkout's commit. */
    @get:Internal
    abstract val commit: Property<String>

    /** Whether the checkout has changes, untracked files included. */
    @get:Internal
    abstract val dirty: Property<Boolean>

    override fun asArguments(): Iterable<String> {
        val root = File(root.get())
        val given = given.get()
        val checkout =
            EVAL_RUN_CHECKOUT.mapValues { (_, path) -> File(root, path).path } +
                mapOf(EVAL_COMMIT to commit.get().trim(), EVAL_DIRTY to "${dirty.get()}")
        given.keys.firstOrNull { it in checkout }?.let { name ->
            throw GradleException("the checkout gives -P$name; do not pass it")
        }
        return listOf(command.get()) + (given + checkout).toSortedMap().map { (name, value) -> "$name=$value" }
    }
}

/** The values the checkout gives `evalRun`, by name: paths relative to the repository root. */
internal val EVAL_RUN_CHECKOUT: Map<String, String> =
    mapOf(
        "eval.tasksDir" to "eval/tasks",
        "eval.devicesDir" to "eval/devices",
        "eval.policyRules" to "docs/design/policy-rules.md",
        "eval.files" to "eval/tasks/files",
        "eval.runs" to "eval/build/eval-runs",
    )
private const val EVAL_COMMIT = "eval.commit"
private const val EVAL_DIRTY = "eval.dirty"
