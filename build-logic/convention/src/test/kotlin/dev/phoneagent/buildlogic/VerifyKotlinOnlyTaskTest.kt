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

/** `verifyKotlinOnly` over a project written here: which files it rejects. */
class VerifyKotlinOnlyTaskTest {
    @TempDir
    lateinit var dir: File

    private fun write(path: String) {
        File(dir, path).apply { parentFile.mkdirs() }.writeText("package p;\n")
    }

    private fun project(): Project = ProjectBuilder.builder().withProjectDir(dir.canonicalFile).build()

    /** Runs the task; the marker it wrote. */
    private fun verify(): String {
        val project = project()
        project.verifyKotlinOnly()
        val task = project.tasks.named("verifyKotlinOnly", VerifyKotlinOnlyTask::class.java).get()
        val marker = task.marker.get().asFile
        marker.parentFile.mkdirs()
        task.verify()
        return marker.readText()
    }

    @Test
    fun `a Java file anywhere under src is rejected, Kotlin and generated Java are not`() {
        val rejected =
            listOf(
                "src/main/java/dev/p/Probe.java",
                "src/main/kotlin/dev/p/Probe.java",
                "src/debug/java/dev/p/Probe.java",
                "src/release/java/dev/p/Probe.java",
                "src/test/java/dev/p/ProbeTest.java",
            )
        val kept =
            listOf(
                "src/main/kotlin/dev/p/Probe.kt",
                "src/main/aidl/dev/p/IProbe.aidl",
                "build/generated/aidl_source_output_dir/debug/out/dev/p/IProbe.java",
            )
        (rejected + kept).forEach { write(it) }
        val found = project().javaSources().files.map { it.relativeTo(dir.canonicalFile).invariantSeparatorsPath }
        assertEquals(rejected.toSet(), found.toSet())

        val failure = assertThrows<GradleException> { verify() }
        assertEquals(
            "Java sources, which detekt does not read (ADR 2026-11-14-onboarding, decision 3):\n" +
                rejected.sorted().joinToString("\n") { "  $it" } +
                "\nWrite them in Kotlin.",
            failure.message,
        )
    }

    @Test
    fun `Kotlin sources alone pass`() {
        write("src/main/kotlin/dev/p/Probe.kt")
        write("build/generated/aidl_source_output_dir/debug/out/dev/p/IProbe.java")
        assertEquals("no Java sources\n", verify())
    }

    @Test
    fun `check runs it`() {
        val project = project()
        project.pluginManager.apply("base")
        project.verifyKotlinOnly()
        val check = project.tasks.named("check").get()
        assertTrue(check.taskDependencies.getDependencies(check).any { it.name == "verifyKotlinOnly" })
    }
}
