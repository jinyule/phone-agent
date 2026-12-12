package dev.phoneagent.buildlogic

import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.DefaultTask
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
            val read =
                tasks.register<ReadTestFixturesWiringTask>(READ_TASK) {
                    description = "Reads what check runs for verifyTestFixturesWiring while the task graph is built."
                    // What check runs is resolved while Gradle builds the task graph: after all the
                    // wiring and before any task runs. Later, another module's task named by its
                    // path cannot be resolved: once the graph is ready Gradle refuses, and while the
                    // verify task runs it waits on the configuration of the projects. This adds
                    // nothing to the graph.
                    dependsOn(
                        provider {
                            verify.get().checkRuns.set(tasks.getByName("check").runsThrough())
                            emptyList<Task>()
                        },
                    )
                }
            verify.configure { dependsOn(read) }
        }
}

/**
 * Paths of the tasks this one depends on, directly or through other tasks. No module's
 * [ReadTestFixturesWiringTask] is followed: its dependency is a reading like this one, which
 * another module's may be in the middle of; the verify task's other dependencies are.
 *
 * A reading is recognized by an `is ReadTestFixturesWiringTask` test. If two modules' buildscript
 * classpaths cause different class loaders to define that task class, the class identities
 * differ and the test misses the other module's reading. If both checks reach the other's
 * verify task, the readings then start each other and Gradle reports "Circular evaluation
 * detected". Declaring the convention JAR in two buildscript classpaths can still share a
 * class identity. This build loads the convention once, from the included build-logic.
 */
internal fun Task.runsThrough(): Set<String> {
    val seen = mutableSetOf<String>()
    val next = ArrayDeque(listOf(this))
    while (next.isNotEmpty()) {
        val task = next.removeFirst()
        for (dependency in task.taskDependencies.getDependencies(task)) {
            if (dependency !is ReadTestFixturesWiringTask && seen.add(dependency.path)) next.add(dependency)
        }
    }
    return seen
}

/**
 * Has no action: its dependency reads what the module's `check` runs into the verify task's
 * [VerifyTestFixturesWiringTask.checkRuns] while the task graph is built, so that reading is a
 * node of its own, which [runsThrough] does not follow in any module.
 */
abstract class ReadTestFixturesWiringTask : DefaultTask()

/** The task that checks the other conventions took up the fixtures. */
internal const val VERIFY_TASK = "verifyTestFixturesWiring"

/** The task whose dependency reads what check runs for [VERIFY_TASK]. */
internal const val READ_TASK = "readTestFixturesWiring"

private const val KOVER = "org.jetbrains.kotlinx.kover"

/** The Gradle plugin of test fixtures; the other conventions react to it. */
internal const val JAVA_TEST_FIXTURES = "java-test-fixtures"
