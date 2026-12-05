package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * `verifyCiRunsChecks`: which words of a workflow are its run commands, when a task counts as named
 * by them, and what is read as the verify tasks `check` runs.
 */
class VerifyCiRunsChecksTaskTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun aOneLineRunAndARunBlockAreCommands() {
        val words =
            ciRunWords(
                """
                jobs:
                  a:
                    steps:
                      - name: one line
                        run: ./gradlew :a:one two --continue
                      - run: |
                          args=(:a:three --continue)
                          ./gradlew "${'$'}{args[@]}" four

                          ./gradlew five
                        env:
                          X: :a:six
                      - name: after the block
                        run: ./gradlew seven
                """.trimIndent(),
            )
        for (word in listOf(":a:one", "two", ":a:three", "four", "five", "seven")) {
            assertTrue(word in words, "$word in $words")
        }
        assertTrue(":a:six" !in words, "a key after the block is not part of it: $words")
    }

    @Test
    fun namesOutsideRunCommandsDoNotCount() {
        val words =
            ciRunWords(
                """
                # :a:inAYamlComment
                jobs:
                  a:
                    steps:
                      - name: Runs :a:inAStepName
                        run: ./gradlew :a:run # :a:inATrailingComment
                      - run: |
                          # :a:inAShellComment
                          ./gradlew :a:block
                """.trimIndent(),
            )
        assertEquals(setOf("./gradlew", ":a:run", ":a:block"), words)
    }

    @Test
    fun aTaskGradleIsToldToLeaveOutIsNotRun() {
        val words = ciRunWords("    run: ./gradlew check -x :a:skipped --exclude-task=:a:alsoSkipped :a:run\n")
        assertEquals(setOf("./gradlew", "check", ":a:run"), words)
    }

    @Test
    fun aTaskIsNamedByItsPathOrItsBareName() {
        val tasks = setOf(":verifyRoot", ":a:verifyByPath", ":b:verifyByName", ":c:verifyByName", ":d:verifyMissing")
        val words = setOf(":verifyRoot", ":a:verifyByPath", "verifyByName", ":e:verifyMissing", ":d:verify")
        assertEquals(listOf(":d:verifyMissing"), notRunByCi(tasks, words))
        assertEquals(
            listOf(":a:verifyByPath", ":verifyRoot"),
            notRunByCi(setOf(":verifyRoot", ":a:verifyByPath"), setOf()),
        )
    }

    @Test
    fun verifyTasksAreTheOnesNamedVerify() {
        for (name in listOf("verifyKotlinOnly", "verifyDebugSettingsWriters", "koverVerify", "koverVerifyCritical")) {
            assertTrue(isVerifyTask(name), name)
        }
        for (name in listOf("test", "detektMain", "lintDebug", "spotlessCheck")) {
            assertTrue(!isVerifyTask(name), name)
        }
    }

    /** A root project with `:a`; the read verify task of the root, with [workflow] as the CI workflow. */
    private fun build(workflow: String): VerifyCiRunsChecksTask {
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        val a =
            ProjectBuilder
                .builder()
                .withParent(root)
                .withName("a")
                .build()
        File(dir, CI_WORKFLOW).apply { parentFile.mkdirs() }.writeText(workflow)
        for (project in listOf(root, a)) project.pluginManager.apply("base")
        a.withCheck()
        root.verifyCiRunsChecks()
        val read = root.tasks.getByName("readCiRunsChecks")
        read.taskDependencies.getDependencies(read)
        return root.tasks.getByName("verifyCiRunsChecks") as VerifyCiRunsChecksTask
    }

    /**
     * `check` depends directly on `verifyDirect`, on `kover…Verify`, and on `lint`, which is no
     * verify task; `verifyThrough` it reaches only through `verifyDirect`.
     */
    private fun Project.withCheck() {
        val through = tasks.register("verifyThrough")
        val direct = tasks.register("verifyDirect") { dependsOn(through) }
        val kover = tasks.register("koverVerify")
        val lint = tasks.register("lint")
        tasks.named("check") { dependsOn(direct, kover, lint) }
    }

    @Test
    fun whatIsReadIsTheVerifyTasksEachProjectsCheckDependsOnDirectly() {
        val verify = build("")
        assertEquals(setOf(":verifyCiRunsChecks", ":a:verifyDirect", ":a:koverVerify"), verify.checkRuns.get())
    }

    @Test
    fun aVerifyTaskNoRunCommandNamesFailsTheCheck() {
        val verify = build("jobs:\n  a:\n    steps:\n      - run: ./gradlew verifyCiRunsChecks :a:koverVerify\n")
        verify.marker.set(File(dir, "verified"))
        val failure = assertThrows<GradleException> { verify.verify() }
        assertEquals(
            "$CI_WORKFLOW: no run command names these tasks, which check runs:\n  :a:verifyDirect\n" +
                "List each in a job that all-checks-passed needs (engineering-baseline §5).",
            failure.message,
        )
    }

    @Test
    fun withEveryVerifyTaskNamedTheCheckPasses() {
        val verify =
            build("jobs:\n  a:\n    steps:\n      - run: ./gradlew verifyCiRunsChecks verifyDirect :a:koverVerify\n")
        val marker = File(dir, "out/verified")
        verify.marker.set(marker)
        verify.verify()
        assertEquals("verified\n", marker.readText())
    }

    @Test
    fun unreadTheCheckFailsRatherThanFindingNothingMissing() {
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        root.pluginManager.apply("base")
        File(dir, CI_WORKFLOW).apply { parentFile.mkdirs() }.writeText("")
        root.verifyCiRunsChecks()
        val verify = root.tasks.getByName("verifyCiRunsChecks") as VerifyCiRunsChecksTask
        verify.marker.set(File(dir, "verified"))
        val failure = assertThrows<GradleException> { verify.verify() }
        assertEquals(":verifyCiRunsChecks: what check runs was not read; read: []", failure.message)
        assertTrue(!File(dir, "verified").exists())
    }
}
