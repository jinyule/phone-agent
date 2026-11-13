package dev.phoneagent.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * `:eval` only, the PC evaluation harness (phase1 §2.1): applies the coverage conventions with the
 * module's own critical packages ([EVAL_CRITICAL_PACKAGES]).
 */
class EvalConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            pluginManager.apply(CoverageConventionPlugin::class.java)
            extensions.configure<CoverageExtension> {
                criticalPackages.set(EVAL_CRITICAL_PACKAGES)
            }
        }
}

/** Packages of `:eval` that need 100 % branch coverage; none until the judge exists. */
internal val EVAL_CRITICAL_PACKAGES: List<String> = emptyList()
