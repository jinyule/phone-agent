package dev.phoneagent.buildlogic

import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * detekt for every Kotlin module, plus reproducible dependency resolution and the module
 * boundaries ([ModuleBoundariesPlugin]).
 *
 * `check` runs the type-resolution tasks (`detektMain`, `detektTest`, and `detektTestFixtures`
 * in a module with test fixtures, [TestFixturesConventionPlugin]): rules such as
 * `SuspendFunSwallowedCancellation` and `ElseCaseInsteadOfExhaustiveWhen` are silently
 * skipped by the plain `detekt` task. The module's detekt tasks hold [InJvmIntellijLock], and
 * always run when CI asks for it ([detektAnalyzesAfreshWhenAsked]).
 */
class QualityConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            pluginManager.apply("dev.detekt")
            detektHoldsInJvmIntellijLock()
            detektAnalyzesAfreshWhenAsked()
            val rootDir = isolated.rootProject.projectDirectory
            extensions.configure<DetektExtension> {
                toolVersion.set(libs.versionOf("detekt"))
                config.setFrom(rootDir.file("config/detekt/detekt.yml"))
                buildUponDefaultConfig.set(true)
                basePath.set(rootDir)
                parallel.set(true)
            }
            tasks.named("check") {
                dependsOn("detektMain", "detektTest")
            }
            checkTestFixturesWithDetekt()
            rejectNonReproducibleVersions()
            pluginManager.apply(ModuleBoundariesPlugin::class.java)
        }
}

/** `check` runs `detektTestFixtures` once `java-test-fixtures` is applied, before or after this. */
internal fun Project.checkTestFixturesWithDetekt() {
    pluginManager.withPlugin(JAVA_TEST_FIXTURES) {
        tasks.named("check") { dependsOn("detektTestFixtures") }
    }
}
