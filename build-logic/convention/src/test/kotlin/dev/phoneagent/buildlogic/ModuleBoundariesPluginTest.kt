package dev.phoneagent.buildlogic

import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** `phoneagent.module-boundaries` on bare Java projects: a dependency on `:eval` fails, others do not. */
class ModuleBoundariesPluginTest {
    @TempDir
    lateinit var dir: File

    @BeforeEach
    fun createProjects() {
        File(dir, "settings.gradle").writeText("rootProject.name = 'boundaries'\ninclude 'eval', 'lib', 'other'\n")
        for (name in listOf("eval", "other")) {
            File(dir, name).mkdirs()
            File(dir, "$name/build.gradle").writeText("plugins { id 'java' }\n")
        }
        File(dir, "lib").mkdirs()
    }

    private fun lib(dependencies: String) {
        File(dir, "lib/build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'phoneagent.module-boundaries'
            }
            dependencies {
            $dependencies
            }
            """.trimIndent(),
        )
    }

    private fun runner(): GradleRunner =
        GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withArguments(":lib:dependencies", "--configuration", "runtimeClasspath", "--stacktrace")

    @Test
    fun aDependencyOnEvalFailsAtConfiguration() {
        lib("    implementation project(':eval')")
        val output = runner().buildAndFail().output
        assertTrue(":lib depends on :eval through 'implementation': nothing may depend on :eval" in output, output)
    }

    @Test
    fun aTestOnlyDependencyOnEvalFailsToo() {
        lib("    testImplementation project(':eval')")
        val output = runner().buildAndFail().output
        assertTrue(":lib depends on :eval through 'testImplementation'" in output, output)
    }

    @Test
    fun aDependencyOnAnotherProjectPasses() {
        lib("    implementation project(':other')")
        val output = runner().build().output
        assertTrue("project ':other'" in output, output)
        assertFalse("nothing may depend on" in output, output)
    }

    @Test
    fun evalItselfMayDependOnOtherProjects() {
        eval("implementation project(':other')")
        val output = evalDependencies("runtimeClasspath")
        assertTrue("project ':other'" in output, output)
    }

    /** Kover adds a dependency of every module on itself, in its `kover` configuration. */
    @Test
    fun evalMayDependOnItself() {
        eval("self project(':eval')")
        val output = evalDependencies("self")
        assertTrue("project ':eval'" in output, output)
    }

    private fun eval(dependency: String) {
        File(dir, "eval/build.gradle").writeText(
            """
            plugins {
                id 'java'
                id 'phoneagent.module-boundaries'
            }
            configurations { self }
            dependencies {
                $dependency
            }
            """.trimIndent(),
        )
        lib("")
    }

    private fun evalDependencies(configuration: String): String =
        GradleRunner
            .create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withArguments(":eval:dependencies", "--configuration", configuration, "--stacktrace")
            .build()
            .output
}
