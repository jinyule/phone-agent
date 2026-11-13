package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.tasks.JavaExec
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `evalJudge` on a bare Java project: its main, its arguments, and that nothing runs it. */
class EvalJudgeTaskTest {
    @TempDir
    lateinit var dir: File

    private fun project(runDir: String?): Project {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("java")
        registerEvalJudge(project, project.provider { runDir })
        return project
    }

    private fun Project.judge(): JavaExec = tasks.getByName("evalJudge") as JavaExec

    @Test
    fun runsEvalsMainAndIsInTheEvalGroup() {
        val task = project("runs/r1").judge()
        assertEquals("dev.phoneagent.eval.cli.MainKt", task.mainClass.get())
        assertEquals("eval", task.group)
    }

    @Test
    fun aRelativeRunDirectoryStartsAtTheRootAndTheFilesComeFromTheCheckout() {
        val root = dir.canonicalFile
        assertEquals(
            listOf(
                "judge",
                File(root, "runs/r1").path,
                File(root, "eval/tasks").path,
                File(root, "eval/devices").path,
                File(root, "docs/design/policy-rules.md").path,
            ),
            project("runs/r1").judge().argumentProviders.flatMap { it.asArguments() },
        )
    }

    @Test
    fun anAbsoluteRunDirectoryIsKept() {
        val runs = File(dir.canonicalFile, "elsewhere").path
        val arguments = project(runs).judge().argumentProviders.flatMap { it.asArguments() }
        assertEquals(runs, arguments[1])
    }

    @Test
    fun withoutRunDirItFailsSayingWhatToPass() {
        val task = project(null).judge()
        val failure = assertThrows<GradleException> { task.argumentProviders.flatMap { it.asArguments() } }
        assertEquals(
            "evalJudge needs -Peval.runDir=<run directory>, e.g. eval/build/eval-runs/<runId>",
            failure.message,
        )
    }

    @Test
    fun noTaskDependsOnIt() {
        val project = project("runs/r1")
        val judge = project.judge()
        for (task in project.tasks.toList() - judge) {
            assertFalse(judge in task.taskDependencies.getDependencies(task), "${task.name} depends on evalJudge")
        }
    }
}
