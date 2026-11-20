package dev.phoneagent.buildlogic

import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register

/**
 * Test doubles a module shares with the tests of other modules (`src/testFixtures`,
 * docs/design/engineering-baseline.md §3.1): applies `java-test-fixtures`, so that a module's build
 * file says it has them. Another module's tests use them through
 * `testImplementation(testFixtures(project(":core")))`; the module's own tests see them as they see
 * its main sources. Like tests, they are compiled without explicitApi and may use the module's
 * internals.
 *
 * What the other conventions do about them is theirs, for any module with `java-test-fixtures`:
 * detekt in [QualityConventionPlugin], coverage in [CoverageConventionPlugin]. That they did is
 * checked by `verifyTestFixturesWiring` ([VerifyTestFixturesWiringTask]), part of `check` and run
 * by CI's static job.
 */
class TestFixturesConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            pluginManager.apply(JAVA_TEST_FIXTURES)
            val module = path
            val verify =
                tasks.register<VerifyTestFixturesWiringTask>(VERIFY_TASK) {
                    description = "Fails unless check runs detekt on the test fixtures and Kover leaves them out."
                    group = "verification"
                    modulePath.set(module)
                    kover.convention(false)
                    koverExcludes.convention(emptySet())
                    marker.set(layout.buildDirectory.file("test-fixtures-wiring/verified"))
                }
            pluginManager.withPlugin(KOVER) {
                val excluded =
                    extensions
                        .getByType<KoverProjectExtension>()
                        .currentProject.sources.excludedSourceSets
                verify.configure {
                    kover.set(true)
                    koverExcludes.set(excluded)
                }
            }
            tasks.named("check") { dependsOn(verify) }
            verify.configure {
                // What check runs is resolved while Gradle builds the task graph: after all the
                // wiring and before any task runs. Later, another module's task named by its
                // path cannot be resolved: once the graph is ready Gradle refuses, and while this
                // task runs it waits on the configuration of the projects. The task adds nothing
                // to the graph here.
                val self = this
                dependsOn(
                    provider {
                        checkRuns.set(tasks.getByName("check").runsThrough(self))
                        emptyList<Task>()
                    },
                )
            }
        }
}

/**
 * Paths of the tasks this one depends on, directly or through other tasks. [verify] is not
 * followed: its dependencies are what is being resolved.
 */
internal fun Task.runsThrough(verify: Task): Set<String> {
    val seen = mutableSetOf<String>()
    val next = ArrayDeque(listOf(this))
    while (next.isNotEmpty()) {
        val task = next.removeFirst()
        for (dependency in task.taskDependencies.getDependencies(task)) {
            if (seen.add(dependency.path) && dependency != verify) next.add(dependency)
        }
    }
    return seen
}

/** The task that checks the other conventions took up the fixtures. */
internal const val VERIFY_TASK = "verifyTestFixturesWiring"

private const val KOVER = "org.jetbrains.kotlinx.kover"

/** The Gradle plugin of test fixtures; the other conventions react to it. */
internal const val JAVA_TEST_FIXTURES = "java-test-fixtures"
