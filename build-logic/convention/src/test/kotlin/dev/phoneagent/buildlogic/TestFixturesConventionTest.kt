package dev.phoneagent.buildlogic

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the conventions do about test fixtures follows `java-test-fixtures`, however it comes and
 * whenever: `check` runs detekt on them ([checkTestFixturesWithDetekt]) and Kover leaves them out
 * ([leaveTestFixturesOut]). A project without it gets neither. That the task is detekt's and the
 * exclusion is Kover's is shown by the build itself (core's `check` runs `detektTestFixtures`, its
 * Kover report has no class of the fixtures).
 */
class TestFixturesConventionTest {
    private fun javaProject(): Project = ProjectBuilder.builder().build().also { it.pluginManager.apply("java") }

    private fun Project.checkDependsOnDetektOfFixtures(): Boolean =
        "detektTestFixtures" in tasks.getByName("check").dependsOn

    @Test
    fun theConventionGivesAProjectTestFixtures() {
        val project = javaProject()

        project.pluginManager.apply(TestFixturesConventionPlugin::class.java)

        assertTrue(project.pluginManager.hasPlugin("java-test-fixtures"))
    }

    @Test
    fun checkRunsDetektOnFixturesAppliedAfterwardsOrBefore() {
        val later = javaProject()
        later.checkTestFixturesWithDetekt()
        later.pluginManager.apply(TestFixturesConventionPlugin::class.java)
        val before = javaProject()
        before.pluginManager.apply("java-test-fixtures")
        before.checkTestFixturesWithDetekt()

        assertTrue(later.checkDependsOnDetektOfFixtures())
        assertTrue(before.checkDependsOnDetektOfFixtures())
    }

    @Test
    fun checkRunsNoDetektOfFixturesInAProjectWithout() {
        val project = javaProject()

        project.checkTestFixturesWithDetekt()

        assertFalse(project.checkDependsOnDetektOfFixtures())
    }

    @Test
    fun koverLeavesOutFixturesAppliedAfterwardsOrBefore() {
        val later = javaProject()
        val laterExcluded = later.objects.setProperty(String::class.java)
        later.leaveTestFixturesOut(laterExcluded)
        later.pluginManager.apply(TestFixturesConventionPlugin::class.java)
        val before = javaProject()
        val beforeExcluded = before.objects.setProperty(String::class.java)
        before.pluginManager.apply("java-test-fixtures")
        before.leaveTestFixturesOut(beforeExcluded)

        assertEquals(setOf("testFixtures"), laterExcluded.get())
        assertEquals(setOf("testFixtures"), beforeExcluded.get())
    }

    @Test
    fun koverLeavesOutNothingInAProjectWithout() {
        val project = javaProject()
        val excluded = project.objects.setProperty(String::class.java)

        project.leaveTestFixturesOut(excluded)

        assertEquals(emptySet<String>(), excluded.get())
    }
}
