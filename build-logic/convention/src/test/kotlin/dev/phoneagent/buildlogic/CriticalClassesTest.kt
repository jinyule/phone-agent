package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** [requireCriticalClasses]: every critical package must have its own class files. */
class CriticalClassesTest {
    @TempDir
    lateinit var root: File

    private fun classFile(path: String) {
        File(root, path).apply { parentFile.mkdirs() }.writeText("")
    }

    @Test
    fun packagesWithClassesPass() {
        classFile("dev/phoneagent/core/policy/PolicyEngine.class")
        classFile("dev/phoneagent/core/agent/AgentLoop.class")
        assertDoesNotThrow {
            requireCriticalClasses(
                ":core",
                listOf("dev.phoneagent.core.policy", "dev.phoneagent.core.agent"),
                setOf(root),
            )
        }
    }

    @Test
    fun aClassInAnyOfTheDirectoriesCounts() {
        val other = File(root, "java").apply { mkdirs() }
        File(other, "dev/phoneagent/eval/judge/Judge.class").apply { parentFile.mkdirs() }.writeText("")
        assertDoesNotThrow { requireCriticalClasses(":eval", listOf("dev.phoneagent.eval.judge"), setOf(root, other)) }
    }

    @Test
    fun aMissingPackageFailsAndIsNamed() {
        classFile("dev/phoneagent/core/policy/PolicyEngine.class")
        val error =
            assertThrows<GradleException> {
                requireCriticalClasses(
                    ":core",
                    listOf("dev.phoneagent.core.policy", "dev.phoneagent.core.agnet"),
                    setOf(root),
                )
            }
        assertEquals(
            ":core: critical packages without classes in the main output: [dev.phoneagent.core.agnet]",
            error.message,
        )
    }

    @Test
    fun classesOnlyInASubpackageDoNotCount() {
        classFile("dev/phoneagent/core/policy/rules/RulesEngine.class")
        assertThrows<GradleException> {
            requireCriticalClasses(
                ":core",
                listOf("dev.phoneagent.core.policy"),
                setOf(root),
            )
        }
    }

    @Test
    fun otherFilesDoNotCount() {
        classFile("dev/phoneagent/core/policy/notes.txt")
        assertThrows<GradleException> {
            requireCriticalClasses(
                ":core",
                listOf("dev.phoneagent.core.policy"),
                setOf(root),
            )
        }
    }
}
