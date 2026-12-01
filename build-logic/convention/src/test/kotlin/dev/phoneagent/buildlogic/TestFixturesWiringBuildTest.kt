package dev.phoneagent.buildlogic

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `verifyTestFixturesWiring` in real builds of a project with modules `:a` (the convention, and a
 * stand-in `detektTestFixtures`) and `:b`, with the configuration cache on and off, run alone and
 * through `check`. What `check` runs is resolved before the task executes; a build that waited on
 * another module's tasks then would not finish, which the timeout turns into a failure. It is
 * followed through other tasks, also ones wired late, and `:b`'s own `detektTestFixtures` is not
 * `:a`'s.
 */
@Timeout(value = 4, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TestFixturesWiringBuildTest {
    @TempDir
    lateinit var dir: File

    /** Writes the project; [a] is added to `:a`'s build script, [b] to `:b`'s. */
    private fun project(
        a: String,
        b: String = "",
    ) {
        File(dir, "settings.gradle").writeText("rootProject.name = 'wiring'\ninclude 'a', 'b'\n")
        File(dir, "b").mkdirs()
        File(dir, "b/build.gradle").writeText("plugins { id 'java' }\n$b\n")
        File(dir, "a").mkdirs()
        File(dir, "a/build.gradle").writeText(
            "plugins {\n    id 'java'\n    id 'phoneagent.test-fixtures'\n}\ntasks.register('detektTestFixtures')\n$a\n",
        )
    }

    private fun runner(
        cache: Boolean,
        vararg tasks: String,
    ): GradleRunner =
        GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withArguments(
                listOf(
                    if (cache) "--configuration-cache" else "--no-configuration-cache",
                    "--rerun-tasks",
                    "--stacktrace",
                ) +
                    tasks,
            )

    private fun BuildResult.verified(): Boolean = "> Task :a:verifyTestFixturesWiring" in output

    @Test
    fun aCheckThatAlsoRunsAnotherModulesTasksIsVerifiedAloneAndThroughCheckWithTheCacheOnOrOff() {
        project("tasks.named('check') { dependsOn('detektTestFixtures', ':b:check') }")
        val runs =
            listOf(true, false).flatMap { cache ->
                listOf(":a:verifyTestFixturesWiring", ":a:check").map { task ->
                    Triple(cache, task, runner(cache, task).build())
                }
            }
        val reused = runner(cache = true, ":a:verifyTestFixturesWiring").build()

        for ((cache, task, result) in runs) {
            assertTrue(result.verified(), "cache $cache, $task:\n${result.output}")
        }
        assertTrue("> Task :b:check" in runs.single { !it.first && it.second == ":a:check" }.third.output)
        assertTrue("Reusing configuration cache" in reused.output && reused.verified(), reused.output)
    }

    @Test
    fun aCheckThatRunsNoDetektOfTheFixturesFailsWithTheCacheOnOrOff() {
        project("tasks.named('check') { dependsOn(':b:check') }")

        for (cache in listOf(true, false)) {
            val output = runner(cache, ":a:verifyTestFixturesWiring").buildAndFail().output
            assertTrue(
                "test fixtures of :a: check does not run :a:detektTestFixtures" in output,
                "cache $cache:\n$output",
            )
        }
    }

    @Test
    fun aCheckThatRunsDetektOfTheFixturesThroughATaskWiredLateIsVerifiedWithTheCacheOnOrOff() {
        project(
            "tasks.register('fixtureQuality') { dependsOn('detektTestFixtures') }\n" +
                "gradle.projectsEvaluated { tasks.named('check') { dependsOn('fixtureQuality') } }",
        )

        for (cache in listOf(true, false)) {
            val result = runner(cache, ":a:verifyTestFixturesWiring").build()
            assertTrue(result.verified(), "cache $cache:\n${result.output}")
        }
    }

    @Test
    fun aCheckThatRunsOnlyAnotherModulesDetektOfItsFixturesFailsWithTheCacheOnOrOff() {
        project(
            "tasks.named('check') { dependsOn(':b:detektTestFixtures') }",
            b = "tasks.register('detektTestFixtures')",
        )

        for (cache in listOf(true, false)) {
            val output = runner(cache, ":a:verifyTestFixturesWiring").buildAndFail().output
            assertTrue(
                "test fixtures of :a: check does not run :a:detektTestFixtures" in output,
                "cache $cache:\n$output",
            )
        }
    }
}
