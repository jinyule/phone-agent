package dev.phoneagent.buildlogic

import kotlinx.kover.gradle.plugin.dsl.AggregationType
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import kotlinx.kover.gradle.plugin.dsl.GroupingEntityType
import kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.SetProperty
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType

/**
 * Kover gates for `:core` (docs/design/engineering-baseline.md §3.1):
 * every class ≥ 90 % line coverage; classes under `core.policy`, `core.agent` and `core.protocol`
 * (with `core.protocol.http`) 100 % branch coverage, verified by the extra `critical` variant
 * (`koverVerifyCritical`).
 *
 * Test fixtures ([TestFixturesConventionPlugin]) are not counted: they are test code, measured by the
 * tests that use them, and a fixture the module's own tests cover less than 90 % would fail
 * `koverVerify` for no fault in the product.
 */
class CoverageConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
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
                        rule("every core class: line coverage >= 90%") {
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
                            includes { packages(*CRITICAL_PACKAGES) }
                        }
                        verifyAppend {
                            rule("core.policy, core.agent and core.protocol: branch coverage = 100%") {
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
            tasks.named("check") {
                dependsOn("koverVerify", "koverVerify${CRITICAL_VARIANT.replaceFirstChar(Char::uppercaseChar)}")
            }
        }

    private companion object {
        const val CRITICAL_VARIANT = "critical"
        const val EXCLUDE_ANNOTATION = "dev.phoneagent.core.ExcludeFromCoverage"
        val CRITICAL_PACKAGES =
            arrayOf("dev.phoneagent.core.policy", "dev.phoneagent.core.agent", "dev.phoneagent.core.protocol")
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
