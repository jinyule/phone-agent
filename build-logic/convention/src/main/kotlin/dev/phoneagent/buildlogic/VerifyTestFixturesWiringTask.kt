package dev.phoneagent.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/**
 * Fails unless the other conventions took up the module's test fixtures
 * ([TestFixturesConventionPlugin]): `check` runs [DETEKT_TASK] ([checkTestFixturesWithDetekt]),
 * and, in a module with Kover, coverage leaves the fixtures out ([leaveTestFixturesOut]). Without
 * this, a convention that stopped calling either would go unnoticed by `check`: detekt would
 * skip the fixtures, and Kover would gate them like product code.
 */
abstract class VerifyTestFixturesWiringTask : DefaultTask() {
    /** The module, for the message. */
    @get:Input
    abstract val modulePath: Property<String>

    /**
     * Names of the tasks the module's `check` depends on, set while the task graph is built
     * ([TestFixturesConventionPlugin]); a plain value by the time the task runs.
     */
    @get:Input
    abstract val checkRuns: SetProperty<String>

    /** Whether the module has Kover; only then is [koverExcludes] looked at. */
    @get:Input
    abstract val kover: Property<Boolean>

    /** The source sets Kover leaves out in the module. */
    @get:Input
    abstract val koverExcludes: SetProperty<String>

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun verify() {
        val missing =
            buildList {
                if (DETEKT_TASK !in checkRuns.get()) {
                    add("check does not run $DETEKT_TASK (QualityConventionPlugin, checkTestFixturesWithDetekt)")
                }
                if (kover.get() && TEST_FIXTURES_SOURCE_SET !in koverExcludes.get()) {
                    add(
                        "Kover counts the $TEST_FIXTURES_SOURCE_SET source set (CoverageConventionPlugin, leaveTestFixturesOut)",
                    )
                }
            }
        if (missing.isNotEmpty()) {
            throw GradleException("test fixtures of ${modulePath.get()}: ${missing.joinToString("; ")}")
        }
        marker
            .get()
            .asFile
            .apply { parentFile.mkdirs() }
            .writeText("verified\n")
    }

    internal companion object {
        /** detekt's type-resolution task for the fixtures. */
        const val DETEKT_TASK = "detektTestFixtures"
    }
}
