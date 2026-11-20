package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.kotlin.dsl.register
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
 * Kover report has no class of the fixtures), and kept so by `verifyTestFixturesWiring`, which
 * `check` runs ([VerifyTestFixturesWiringTask]); its checks are tested here, what it is given in
 * a real build in [TestFixturesWiringBuildTest].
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
    fun checkVerifiesHowTheOtherConventionsTookUpTheFixtures() {
        val project = javaProject()

        project.pluginManager.apply(TestFixturesConventionPlugin::class.java)

        val verify = project.tasks.getByName(VERIFY_TASK) as VerifyTestFixturesWiringTask
        assertTrue(
            verify in
                project.tasks
                    .getByName("check")
                    .taskDependencies
                    .getDependencies(null),
        )
        // What check runs is read while the task graph is built, which takes a build
        // (TestFixturesWiringBuildTest); without Kover nothing is asked of it.
        assertEquals(":", verify.modulePath.get())
        assertFalse(verify.kover.get())
    }

    @Test
    fun theWiringCheckFailsForEachConventionThatDidNotTakeUpTheFixtures() {
        val detekt = setOf("test", VerifyTestFixturesWiringTask.DETEKT_TASK)
        val fixturesLeftOut = setOf("testFixtures")
        val cells =
            listOf(
                Triple("both took them up", detekt, true to fixturesLeftOut),
                Triple("check runs no detekt of them", setOf("test"), true to fixturesLeftOut),
                Triple("Kover counts them", detekt, true to emptySet()),
                Triple("neither", setOf("test"), true to setOf("test")),
                Triple("no Kover in the module", detekt, false to emptySet()),
                Triple("no Kover, no detekt of them", setOf("test"), false to emptySet()),
            )
        val results =
            cells.mapIndexed { i, (name, checkRuns, kover) ->
                val project = ProjectBuilder.builder().build()
                val task =
                    project.tasks.register<VerifyTestFixturesWiringTask>("verify$i") {
                        modulePath.set(":core")
                        this.checkRuns.set(checkRuns)
                        this.kover.set(kover.first)
                        koverExcludes.set(kover.second)
                        marker.set(project.layout.buildDirectory.file("verified"))
                    }
                val failure =
                    try {
                        task.get().verify()
                        "passes"
                    } catch (expected: GradleException) {
                        expected.message
                    }
                "$name: $failure"
            }

        val detektMissing =
            "check does not run detektTestFixtures (QualityConventionPlugin, checkTestFixturesWithDetekt)"
        val koverMissing = "Kover counts the testFixtures source set (CoverageConventionPlugin, leaveTestFixturesOut)"
        assertEquals(
            listOf(
                "both took them up: passes",
                "check runs no detekt of them: test fixtures of :core: $detektMissing",
                "Kover counts them: test fixtures of :core: $koverMissing",
                "neither: test fixtures of :core: $detektMissing; $koverMissing",
                "no Kover in the module: passes",
                "no Kover, no detekt of them: test fixtures of :core: $detektMissing",
            ),
            results,
        )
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
