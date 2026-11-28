package dev.phoneagent.buildlogic

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testkit.runner.TaskOutcome.SUCCESS
import org.gradle.testkit.runner.UnexpectedBuildFailure
import org.junit.jupiter.api.Assertions.assertEquals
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
 * followed through other tasks, also ones wired late, and the verify task's own dependencies;
 * `:b`'s own `detektTestFixtures` is not `:a`'s. When `:b` has the convention too and each module's
 * `check` reaches the other's verify task, each reading of what a `check` runs goes on without
 * starting the other's.
 */
@Timeout(value = 4, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TestFixturesWiringBuildTest {
    @TempDir
    lateinit var dir: File

    /**
     * Writes the project; [a] is added to `:a`'s build script, [b] to `:b`'s. `:b` has the
     * convention and its own stand-in `detektTestFixtures` too when [bFixtures].
     */
    private fun project(
        a: String,
        b: String = "",
        bFixtures: Boolean = false,
    ) {
        File(dir, "settings.gradle").writeText("rootProject.name = 'wiring'\ninclude 'a', 'b'\n")
        File(dir, "b").mkdirs()
        File(dir, "b/build.gradle").writeText(if (bFixtures) "$FIXTURES$b\n" else "plugins { id 'java' }\n$b\n")
        File(dir, "a").mkdirs()
        File(dir, "a/build.gradle").writeText("$FIXTURES$a\n")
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

    /**
     * Runs each of [tasks] with the configuration cache on and off, each as a build that is to
     * succeed; one that fails does not stop the others.
     */
    private fun verifyRuns(vararg tasks: String): Map<String, VerifyRun> =
        listOf(true, false)
            .flatMap { cache -> tasks.map { cache to it } }
            .associate { (cache, task) -> "cache $cache, $task" to verifyRun(runner(cache, task)) }

    private fun verifyRun(runner: GradleRunner): VerifyRun =
        try {
            VerifyRun(built = true, result = runner.build())
        } catch (failed: UnexpectedBuildFailure) {
            // Asserted once every run has its result, so that the message has all the outputs.
            VerifyRun(built = false, result = failed.buildResult)
        }

    /**
     * Asserts that every one of [runs] built, then that each ended as [expected] says; every run's
     * output is in the messages.
     */
    private fun assertOutcomes(
        expected: Map<String, List<TaskOutcome?>>,
        runs: Map<String, VerifyRun>,
    ) {
        val outputs = { runs.entries.joinToString("\n") { (run, result) -> "$run:\n${result.output}" } }
        assertEquals(emptyList<String>(), runs.filterValues { !it.built }.keys.toList()) {
            "runs whose build failed\n${outputs()}"
        }
        assertEquals(expected, runs.mapValues { it.value.outcomes }) { outputs() }
    }

    /**
     * One run: whether its build succeeded, how the verify task of `:a` and of `:b` ended (null:
     * not in the build), and the output.
     */
    private class VerifyRun(
        val built: Boolean,
        result: BuildResult,
    ) {
        val outcomes: List<TaskOutcome?> = listOf(":a", ":b").map { result.task("$it:$VERIFY_TASK")?.outcome }
        val output: String = result.output
    }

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

    @Test
    fun twoModulesWhoseChecksEachReachTheOthersVerifyTaskAreVerifiedWithTheCacheOnOrOff() {
        // No cycle among the tasks: each check runs its own detekt and, through a task of the
        // other module, the other's verify task, not the other's check.
        fun crossed(other: String) =
            "tasks.named('check') { dependsOn('detektTestFixtures', ':$other:bridge') }\n" +
                "tasks.register('bridge') { dependsOn('$VERIFY_TASK') }"
        project(crossed("b"), b = crossed("a"), bFixtures = true)

        val runs = verifyRuns(":a:$VERIFY_TASK", ":a:check")

        assertOutcomes(
            listOf(true, false)
                .flatMap { cache ->
                    listOf(
                        "cache $cache, :a:$VERIFY_TASK" to listOf(SUCCESS, null),
                        "cache $cache, :a:check" to listOf(SUCCESS, SUCCESS),
                    )
                }.toMap(),
            runs,
        )
    }

    @Test
    fun aCheckThatRunsDetektOfTheFixturesOnlyThroughTheVerifyTaskIsVerifiedWithTheCacheOnOrOff() {
        project("tasks.named('$VERIFY_TASK') { dependsOn('detektTestFixtures') }")

        val runs = verifyRuns(":a:$VERIFY_TASK", ":a:check")

        assertOutcomes(
            listOf(true, false)
                .flatMap { cache ->
                    listOf(":a:$VERIFY_TASK", ":a:check").map { "cache $cache, $it" to listOf(SUCCESS, null) }
                }.toMap(),
            runs,
        )
    }

    private companion object {
        /** The plugins of a module with the convention, and its stand-in `detektTestFixtures`. */
        const val FIXTURES =
            "plugins {\n    id 'java'\n    id 'phoneagent.test-fixtures'\n}\ntasks.register('detektTestFixtures')\n"
    }
}
