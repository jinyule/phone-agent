package dev.phoneagent.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.newInstance
import org.gradle.process.CommandLineArgumentProvider

/**
 * `:eval` only, the PC evaluation harness (phase1 §2.1): applies the coverage conventions with the
 * module's own critical packages ([EVAL_CRITICAL_PACKAGES]), gives the `test` task the files
 * outside `src/test` that its tests check ([EVAL_TEST_FILES]), as inputs and as system properties
 * holding their paths, and registers `evalJudge` ([registerEvalJudge]) with `-Peval.runDir` and
 * `evalRun` ([registerEvalRun]) with the other `-Peval.*` values and the checkout's git commit and
 * state, which git tells only when `evalRun` runs.
 */
class EvalConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            pluginManager.apply(CoverageConventionPlugin::class.java)
            extensions.configure<CoverageExtension> {
                criticalPackages.set(EVAL_CRITICAL_PACKAGES)
            }
            pluginManager.withPlugin("java") {
                val root = isolated.rootProject.projectDirectory
                val arguments = objects.newInstance<EvalTestArguments>()
                for ((property, path) in EVAL_TEST_FILES) {
                    val file = root.file(path).asFile
                    arguments.files.from(file)
                    arguments.paths.put(property, file.absolutePath)
                }
                tasks.named<Test>("test") {
                    jvmArgumentProviders.add(arguments)
                }
                registerEvalJudge(target, providers.gradleProperty("eval.runDir"))
                val git = root.asFile.path
                registerEvalRun(
                    target,
                    providers.gradlePropertiesPrefixedBy("eval."),
                    providers.exec { commandLine("git", "-C", git, "rev-parse", "HEAD") }.standardOutput.asText,
                    providers
                        .exec { commandLine("git", "-C", git, "status", "--porcelain") }
                        .standardOutput.asText
                        .map { it.isNotBlank() },
                )
            }
        }
}

/**
 * Packages of `:eval` that need 100 % branch coverage: the judge, whose errors are the
 * metrics' errors, and the remote tools, whose pass-through policy is the only PolicyEngine outside core.
 */
internal val EVAL_CRITICAL_PACKAGES: List<String> = listOf("dev.phoneagent.eval.judge", "dev.phoneagent.eval.remote")

/** Files eval's tests read, by system property, relative to the repository root. */
internal val EVAL_TEST_FILES: Map<String, String> =
    mapOf(
        "phoneagent.eval.policyRules" to "docs/design/policy-rules.md",
        "phoneagent.eval.tasks" to "eval/tasks",
        "phoneagent.eval.devices" to "eval/devices",
        "phoneagent.eval.sources" to "eval/src/main/kotlin",
    )

/** The test files of [EvalConventionPlugin]; they count by content and relative path, not by where the checkout is. */
abstract class EvalTestArguments : CommandLineArgumentProvider {
    /** The files, as inputs of the test task. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val files: ConfigurableFileCollection

    /** Absolute path by system property; not an input, so the cache key is relocatable. */
    @get:Internal
    abstract val paths: MapProperty<String, String>

    override fun asArguments(): Iterable<String> = paths.get().map { (property, path) -> "-D$property=$path" }
}
