package dev.phoneagent.buildlogic

import dev.detekt.gradle.Detekt
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task

/**
 * The Gradle property that makes every detekt analysis of the build run: CI's static job sets it
 * to `true` (engineering-baseline §2). detekt only prints a line when its analysis meets compiler
 * errors and the task succeeds; a result taken from the build cache or left up to date prints
 * nothing, so CI could not see the errors of an analysis it did not run.
 */
internal const val FRESH_DETEKT_PROPERTY = "phoneagent.ci.freshDetekt"

private const val FRESH_DETEKT_REASON = "$FRESH_DETEKT_PROPERTY is true: detekt analyzes afresh"

/**
 * Every [Detekt] task of this project neither loads its outputs from the build cache nor stores
 * them, and is never up to date, when [FRESH_DETEKT_PROPERTY] is `true`; otherwise they are left
 * as detekt makes them (cacheable). The property is read while the project is configured, so it is
 * an input of the configuration cache.
 */
internal fun Project.detektAnalyzesAfreshWhenAsked() {
    analyzeAfreshWhenAsked(Detekt::class.java)
}

/**
 * Every task of [type] in this project always runs ([analyzeAfresh]) when [FRESH_DETEKT_PROPERTY]
 * is `true`, read while the project is configured ([freshDetekt]). [detektAnalyzesAfreshWhenAsked]
 * with detekt's task type; tests give a stand-in.
 */
internal fun <T : Task> Project.analyzeAfreshWhenAsked(type: Class<T>) {
    analyzeAfresh(type, freshDetekt(providers.gradleProperty(FRESH_DETEKT_PROPERTY).orNull))
}

/** Whether [value] of [FRESH_DETEKT_PROPERTY] asks for it: unset or `false` is no, `true` yes; anything else fails. */
internal fun freshDetekt(value: String?): Boolean =
    when (value) {
        null, "false" -> false
        "true" -> true
        else -> throw GradleException("$FRESH_DETEKT_PROPERTY is '$value'; it is true, false or unset")
    }

/** When [fresh], every task of [type] in this project, also one registered later, always runs. */
internal fun <T : Task> Project.analyzeAfresh(
    type: Class<T>,
    fresh: Boolean,
) {
    if (!fresh) return
    tasks.withType(type).configureEach {
        outputs.doNotCacheIf(FRESH_DETEKT_REASON) { true }
        outputs.upToDateWhen { false }
    }
}
