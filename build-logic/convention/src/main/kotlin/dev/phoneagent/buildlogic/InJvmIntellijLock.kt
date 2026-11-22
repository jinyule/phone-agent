package dev.phoneagent.buildlogic

import com.diffplug.gradle.spotless.SpotlessDiagnoseTask
import com.diffplug.gradle.spotless.SpotlessTask
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektCreateBaselineTask
import dev.detekt.gradle.DetektGenerateConfigTask
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.kotlin.dsl.withType

/**
 * Held by every task that starts IntelliJ inside the Gradle JVM: detekt's tasks and Spotless's
 * formatting and diagnose tasks (ktlint). At most one holder runs at a time.
 *
 * ktlint 1.8.0 sets the JVM-wide system property `idea.config.path` while it starts and clears it
 * again afterwards when it was unset. detekt's start-up sets that property only when it is unset and
 * reads it again a moment later; when ktlint's clear falls in between, detekt fails with "Could not
 * find installation home path", and every later detekt task in that JVM with "Could not initialize
 * class ...PluginEnabler".
 */
abstract class InJvmIntellijLock : BuildService<BuildServiceParameters.None>

/** The build's one [InJvmIntellijLock], registered on first use. */
internal fun Project.inJvmIntellijLock(): Provider<InJvmIntellijLock> =
    gradle.sharedServices.registerIfAbsent("inJvmIntellijLock", InJvmIntellijLock::class.java) {
        maxParallelUsages.set(1)
    }

/**
 * Every detekt task of this project holds [InJvmIntellijLock]. All three task types run detekt
 * inside this JVM; only `detekt.use.worker.api`, which this build does not set, moves them to
 * worker processes.
 */
internal fun Project.detektHoldsInJvmIntellijLock() {
    val lock = inJvmIntellijLock()
    tasks.withType<Detekt>().configureEach { usesService(lock) }
    tasks.withType<DetektCreateBaselineTask>().configureEach { usesService(lock) }
    tasks.withType<DetektGenerateConfigTask>().configureEach { usesService(lock) }
}

/**
 * Every Spotless task of this project that runs the formatter steps, ktlint among them, inside this
 * JVM holds [InJvmIntellijLock]: the formatting tasks and the diagnose tasks. The `Check` and `Apply`
 * tasks only read the formatting tasks' output.
 */
internal fun Project.spotlessHoldsInJvmIntellijLock() {
    val lock = inJvmIntellijLock()
    tasks.withType<SpotlessTask>().configureEach { usesService(lock) }
    tasks.withType<SpotlessDiagnoseTask>().configureEach { usesService(lock) }
}
