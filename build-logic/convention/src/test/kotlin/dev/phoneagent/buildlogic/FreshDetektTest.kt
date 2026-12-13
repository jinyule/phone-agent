package dev.phoneagent.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.internal.TaskInternal
import org.gradle.api.internal.TaskOutputsInternal
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * [analyzeAfresh] on a cacheable stand-in for detekt's task, and how [freshDetekt] reads
 * [FRESH_DETEKT_PROPERTY]. What the task's outputs say about caching and being up to date is read
 * from Gradle's internal view of them, the one its execution asks. Real builds that read the
 * property are in [FreshDetektBuildTest]; that the real detekt tasks of the build run every time
 * with the property set, from the build cache and up to date without it, is shown by running the
 * build (engineering-baseline §2).
 */
class FreshDetektTest {
    @CacheableTask
    abstract class Analysis : DefaultTask() {
        @get:OutputFile
        abstract val report: RegularFileProperty

        @TaskAction
        fun analyze(): Unit = Unit
    }

    @CacheableTask
    abstract class OtherWork : DefaultTask() {
        @get:OutputFile
        abstract val result: RegularFileProperty

        @TaskAction
        fun work(): Unit = Unit
    }

    private fun project(): Project = ProjectBuilder.builder().build()

    /** Whether Gradle may take [task] as up to date and may cache it, as its outputs say. */
    private fun shortCuts(task: Task): Pair<Boolean, Boolean> {
        val outputs = task.outputs as TaskOutputsInternal
        val upToDate = outputs.upToDateSpec.isSatisfiedBy(task as TaskInternal)
        val cacheable =
            outputs.cacheIfSpecs.all { it.isSatisfiedBy(task) } &&
                outputs.doNotCacheIfSpecs.none { it.isSatisfiedBy(task) }
        return upToDate to cacheable
    }

    @Test
    fun askedForItEveryTaskOfTheTypeIsNeitherUpToDateNorCachedAlsoOneRegisteredLater() {
        val project = project()
        val before = project.tasks.register<Analysis>("detektMain").get()

        project.analyzeAfresh(Analysis::class.java, fresh = true)
        val after = project.tasks.register<Analysis>("detektTest").get()

        assertEquals(listOf(false to false, false to false), listOf(before, after).map(::shortCuts))
    }

    @Test
    fun askedForItOtherTasksKeepTheirShortCuts() {
        val project = project()
        val other = project.tasks.register<OtherWork>("lintDebug").get()

        project.analyzeAfresh(Analysis::class.java, fresh = true)

        assertEquals(true to true, shortCuts(other))
    }

    @Test
    fun notAskedForItTheTasksStayCacheableAndMayBeUpToDate() {
        val project = project()
        val task = project.tasks.register<Analysis>("detektMain").get()

        project.analyzeAfresh(Analysis::class.java, fresh = false)

        assertEquals(true to true, shortCuts(task))
    }

    @Test
    fun thePropertyIsTrueFalseOrUnset() {
        assertEquals(listOf(false, false, true), listOf(null, "false", "true").map(::freshDetekt))
    }

    @Test
    fun anyOtherValueOfThePropertyFailsNamingIt() {
        for (value in listOf("", "TRUE", "yes", "1", " true")) {
            val failure = assertThrows(GradleException::class.java) { freshDetekt(value) }
            assertEquals("$FRESH_DETEKT_PROPERTY is '$value'; it is true, false or unset", failure.message)
        }
    }
}
