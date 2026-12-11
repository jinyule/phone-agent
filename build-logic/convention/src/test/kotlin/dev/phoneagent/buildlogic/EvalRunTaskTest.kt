package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.tasks.JavaExec
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `evalRun` and `evalProbe` on a bare Java project: their main, arguments, where they run, and that nothing runs them. */
class EvalRunTaskTest {
    @TempDir
    lateinit var dir: File

    private var gitRead = 0

    private fun project(given: Map<String, String>): Project {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("java")
        val commit = project.provider { "0123456789abcdef0123456789abcdef01234567\n".also { gitRead++ } }
        registerEvalRun(project, project.provider { given }, commit, project.provider { true })
        return project
    }

    private fun Project.run(): JavaExec = tasks.getByName("evalRun") as JavaExec

    private fun Project.probe(): JavaExec = tasks.getByName("evalProbe") as JavaExec

    private fun JavaExec.arguments(): List<String> = argumentProviders.flatMap { it.asArguments() }

    @Test
    fun bothRunEvalsMainInTheEvalGroupFromTheRepositoryRoot() {
        val project = project(emptyMap())
        for (task in listOf(project.run(), project.probe())) {
            assertEquals("dev.phoneagent.eval.cli.MainKt", task.mainClass.get())
            assertEquals("eval", task.group)
            assertEquals(dir.canonicalFile, task.workingDir.canonicalFile)
        }
        assertEquals(
            "Probes a device with tasks, without the model gateway: -Peval.device, -Peval.tasks, ...",
            project.probe().description,
        )
    }

    @Test
    fun theProbeRunsEvalsProbeCommandWithTheSameValues() {
        val project = project(mapOf("eval.device" to "d"))
        val run = project.run().arguments()
        assertEquals(listOf("probe") + run.drop(1), project.probe().arguments())
        assertEquals("run", run.first())
    }

    @Test
    fun theGivenValuesAndTheCheckoutsArePassedInNameOrder() {
        val root = dir.canonicalFile
        val given = mapOf("eval.maxRequests" to "40", "eval.apk" to "app/build/a.apk", "eval.device" to "d")
        assertEquals(
            listOf(
                "run",
                "eval.apk=app/build/a.apk",
                "eval.commit=0123456789abcdef0123456789abcdef01234567",
                "eval.device=d",
                "eval.devicesDir=${File(root, "eval/devices").path}",
                "eval.dirty=true",
                "eval.files=${File(root, "eval/tasks/files").path}",
                "eval.maxRequests=40",
                "eval.policyRules=${File(root, "docs/design/policy-rules.md").path}",
                "eval.runs=${File(root, "eval/build/eval-runs").path}",
                "eval.tasksDir=${File(root, "eval/tasks").path}",
            ),
            project(given).run().arguments(),
        )
    }

    @Test
    fun aValueTheCheckoutGivesCannotBePassed() {
        for (name in EVAL_RUN_CHECKOUT.keys + listOf("eval.commit", "eval.dirty")) {
            val task = project(mapOf(name to "x")).run()
            val failure = assertThrows<GradleException>(name) { task.arguments() }
            assertEquals("the checkout gives -P$name; do not pass it", failure.message)
        }
    }

    @Test
    fun gitIsReadOnlyWhenTheArgumentsAre() {
        val task = project(emptyMap()).run()
        assertEquals(0, gitRead)
        task.arguments()
        assertEquals(1, gitRead)
    }

    @Test
    fun noTaskDependsOnEither() {
        val project = project(emptyMap())
        val live = setOf(project.run(), project.probe())
        for (task in project.tasks.toList() - live) {
            val on = task.taskDependencies.getDependencies(task).intersect(live)
            assertEquals(emptySet<Any>(), on, "${task.name} depends on $on")
        }
    }
}
