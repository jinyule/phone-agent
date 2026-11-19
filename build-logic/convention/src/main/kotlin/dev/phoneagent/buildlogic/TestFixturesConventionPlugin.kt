package dev.phoneagent.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * Test doubles a module shares with the tests of other modules (`src/testFixtures`,
 * docs/design/engineering-baseline.md §3.1): applies `java-test-fixtures`, so that a module's build
 * file says it has them. Another module's tests use them through
 * `testImplementation(testFixtures(project(":core")))`; the module's own tests see them as they see
 * its main sources. Like tests, they are compiled without explicitApi and may use the module's
 * internals.
 *
 * What the other conventions do about them is theirs, for any module with `java-test-fixtures`:
 * detekt in [QualityConventionPlugin], coverage in [CoverageConventionPlugin].
 */
class TestFixturesConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.pluginManager.apply(JAVA_TEST_FIXTURES)
    }
}

/** The Gradle plugin of test fixtures; the other conventions react to it. */
internal const val JAVA_TEST_FIXTURES = "java-test-fixtures"
