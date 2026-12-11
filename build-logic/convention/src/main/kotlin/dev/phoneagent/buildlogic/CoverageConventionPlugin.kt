package dev.phoneagent.buildlogic

import kotlinx.kover.gradle.plugin.dsl.AggregationType
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import kotlinx.kover.gradle.plugin.dsl.GroupingEntityType
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.getByType
import java.io.File

/**
 * Kover gates (docs/design/engineering-baseline.md §3.1):
 * every class ≥ 90 % line coverage; classes under the critical packages
 * ([CoverageExtension.criticalPackages], `core.policy`, `core.agent`, `core.protocol` and
 * `core.model.chatgpt` with their subpackages unless the module sets its own) 100 % branch
 * coverage, verified by the extra `critical` variant (`koverVerifyCritical`).
 *
 * Test fixtures ([TestFixturesConventionPlugin]) are not counted: they are test code, measured by the
 * tests that use them, and a fixture the module's own tests cover less than 90 % would fail
 * `koverVerify` for no fault in the product.
 */
class CoverageConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            val settings =
                extensions.create<CoverageExtension>(EXTENSION).apply {
                    criticalPackages.convention(CRITICAL_PACKAGES.toList())
                }
            val module = path
            pluginManager.apply("org.jetbrains.kotlinx.kover")
            extensions.configure<KoverProjectExtension> {
                currentProject {
                    createVariant(CRITICAL_VARIANT) { add("jvm") }
                }
                reports {
                    filters {
                        excludes { annotatedBy(EXCLUDE_ANNOTATION) }
                    }
                    verify {
                        rule("every class of $module: line coverage >= 90%") {
                            groupBy.set(GroupingEntityType.CLASS)
                            bound {
                                minValue.set(90)
                                coverageUnits.set(CoverageUnit.LINE)
                                aggregationForGroup.set(AggregationType.COVERED_PERCENTAGE)
                            }
                        }
                    }
                    variant(CRITICAL_VARIANT) {
                        filtersAppend {
                            includes { packages(settings.criticalPackages.map<Iterable<String>> { it }) }
                        }
                        verifyAppend {
                            rule("critical packages of $module: branch coverage = 100%") {
                                groupBy.set(GroupingEntityType.CLASS)
                                bound {
                                    minValue.set(100)
                                    coverageUnits.set(CoverageUnit.BRANCH)
                                    aggregationForGroup.set(AggregationType.COVERED_PERCENTAGE)
                                }
                            }
                        }
                    }
                }
            }
            leaveTestFixturesOut(
                extensions
                    .getByType<KoverProjectExtension>()
                    .currentProject.sources.excludedSourceSets,
            )
            val verifyCritical = "koverVerify${CRITICAL_VARIANT.replaceFirstChar(Char::uppercaseChar)}"
            pluginManager.withPlugin("java") {
                val classes =
                    files(extensions.getByType<SourceSetContainer>().named("main").map { it.output.classesDirs })
                tasks.named { it == verifyCritical }.configureEach {
                    val packages = settings.criticalPackages
                    onlyIf("the module has no critical packages") { packages.get().isNotEmpty() }
                    doFirst { requireCriticalClasses(module, packages.get(), classes.files) }
                }
            }
            tasks.named("check") {
                dependsOn("koverVerify", verifyCritical)
            }
        }

    private companion object {
        const val EXTENSION = "phoneagentCoverage"
        const val CRITICAL_VARIANT = "critical"
        const val EXCLUDE_ANNOTATION = "dev.phoneagent.core.ExcludeFromCoverage"
        val CRITICAL_PACKAGES =
            arrayOf(
                "dev.phoneagent.core.policy",
                "dev.phoneagent.core.agent",
                "dev.phoneagent.core.protocol",
                "dev.phoneagent.core.model.chatgpt",
            )
    }
}

/**
 * Kover's [excluded] source sets get the test fixtures once `java-test-fixtures` is applied, before
 * or after this.
 */
internal fun Project.leaveTestFixturesOut(excluded: SetProperty<String>) {
    pluginManager.withPlugin(JAVA_TEST_FIXTURES) { excluded.add(TEST_FIXTURES_SOURCE_SET) }
}

/** The source set of `java-test-fixtures`. */
internal const val TEST_FIXTURES_SOURCE_SET = "testFixtures"

/**
 * Settings of [CoverageConventionPlugin] (`phoneagentCoverage`), set by a module's convention
 * plugin, never in a module's build script.
 */
abstract class CoverageExtension {
    /**
     * Packages (with their subpackages) whose classes need 100 % branch coverage; empty: the module
     * has none and `koverVerifyCritical` is skipped.
     */
    abstract val criticalPackages: ListProperty<String>
}

/**
 * Fails unless each of [packages] has a class file directly in one of [classDirs]: a misspelt or
 * moved critical package would otherwise include nothing and verify nothing.
 */
internal fun requireCriticalClasses(
    module: String,
    packages: List<String>,
    classDirs: Set<File>,
) {
    val empty =
        packages.filter { name ->
            classDirs.none { root ->
                File(root, name.replace('.', '/')).listFiles()?.any { it.isFile && it.name.endsWith(".class") } == true
            }
        }
    if (empty.isNotEmpty()) {
        throw GradleException("$module: critical packages without classes in the main output: $empty")
    }
}
