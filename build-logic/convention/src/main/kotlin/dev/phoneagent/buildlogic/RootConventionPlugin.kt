package dev.phoneagent.buildlogic

import com.diffplug.gradle.spotless.SpotlessExtension
import dev.detekt.gradle.Detekt
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register

/**
 * Root project: repository-wide formatting (Spotless + ktlint), the detekt canary, which proves
 * the detekt configuration still rejects each rule we rely on, the regex portability check, and the
 * check that CI runs every verify task of `check` ([verifyCiRunsChecks]).
 * Formatting and detekt tasks never run at the same time ([InJvmIntellijLock]).
 */
class RootConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            check(this == rootProject) { "phoneagent.root must be applied to the root project only" }
            pluginManager.apply("base")
            configureSpotless()
            configureDetektCanary()
            configureRegexPortability()
            verifyCiRunsChecks()
        }

    private fun Project.configureSpotless() {
        pluginManager.apply("com.diffplug.spotless")
        val ktlintVersion = libs.versionOf("ktlint")
        extensions.configure<SpotlessExtension> {
            kotlin {
                target(sourceTree("**/src/**/*.kt"))
                ktlint(ktlintVersion)
            }
            kotlinGradle {
                target(sourceTree("*.gradle.kts", "**/*.gradle.kts"))
                ktlint(ktlintVersion)
            }
            format("misc") {
                target(
                    sourceTree(
                        "*.md",
                        "**/*.md",
                        "**/*.yml",
                        "**/*.yaml",
                        "**/*.toml",
                        ".gitignore",
                        ".gitattributes",
                        ".editorconfig",
                    ),
                )
                trimTrailingWhitespace()
                endWithNewline()
            }
        }
        spotlessHoldsInJvmIntellijLock()
    }

    /**
     * Files under the root directory matching [includes]. The excludes prune whole directories
     * while the tree is walked. Spotless's `targetExclude` only filters afterwards, so the walk
     * still entered build directories that compile tasks were rewriting in parallel and failed
     * with "Could not read path".
     */
    private fun Project.sourceTree(vararg includes: String): ConfigurableFileTree =
        fileTree(rootDir) {
            include(*includes)
            exclude(PRUNED_DIRECTORIES)
        }

    private fun Project.configureDetektCanary() {
        pluginManager.apply("dev.detekt")
        detektHoldsInJvmIntellijLock()
        detektAnalyzesAfreshWhenAsked()
        val canaryClasspath =
            configurations.register("detektCanaryClasspath") {
                isCanBeConsumed = false
                isCanBeResolved = true
            }
        dependencies.add(canaryClasspath.name, libs.library("kotlinx-coroutines-core"))
        rejectNonReproducibleVersions()

        val canary =
            tasks.register<Detekt>("detektCanary") {
                description = "Runs detekt with the project config on config/detekt/canary (known-bad code)."
                setSource(files("config/detekt/canary"))
                config.setFrom(files("config/detekt/detekt.yml"))
                buildUponDefaultConfig.set(true)
                classpath.setFrom(canaryClasspath)
                jvmTarget.set(JVM_TARGET.toString())
                basePath.set(rootDir.absolutePath)
                ignoreFailures.set(true)
                reports {
                    checkstyle.required.set(true)
                    html.required.set(false)
                    sarif.required.set(false)
                    markdown.required.set(false)
                }
            }
        val verify =
            tasks.register<VerifyDetektCanaryTask>("verifyDetektCanary") {
                description = "Fails unless every rule listed in config/detekt/canary/expected-rules.txt fired."
                group = "verification"
                report.set(canary.flatMap { it.reports.checkstyle.outputLocation })
                expectedRules.set(layout.projectDirectory.file("config/detekt/canary/expected-rules.txt"))
                sources.set(layout.projectDirectory.dir("config/detekt/canary"))
                sourcesPath.set("config/detekt/canary")
                marker.set(layout.buildDirectory.file("detekt-canary/verified"))
            }
        tasks.named("check") { dependsOn(verify) }
    }

    /**
     * `verifyRegexPortability` (part of `check`): every regex in shipped code ([shippedSources]) reads
     * text the same on the JVM, where tests run, and on Android ([RegexPortability]). Test sources run
     * on the JVM only.
     */
    private fun Project.configureRegexPortability() {
        val config = layout.projectDirectory.dir("config/regex-portability")
        val verify =
            tasks.register<VerifyRegexPortabilityTask>("verifyRegexPortability") {
                description = "Fails when a regex in shipped code uses a construct Android reads differently."
                group = "verification"
                sources.from(shippedSources())
                root.set(layout.projectDirectory)
                exceptions.set(config.file("exceptions.txt"))
                canary.set(config.file("canary/Canary.kt"))
                canarySupport.set(config.file("canary/Support.kt"))
                expected.set(config.file("canary/expected.txt"))
                marker.set(layout.buildDirectory.file("regex-portability/verified"))
            }
        tasks.named("check") { dependsOn(verify) }
    }
}

/**
 * Kotlin sources under the root directory that run on a device: every module's main code and its
 * build-type variants ([SHIPPED_SOURCES]), except the modules in [PC_ONLY_MODULES]. [EVAL_PATH] runs
 * only on the PC's JVM, and since nothing may depend on it ([ModuleBoundariesPlugin], phase1 §2.1)
 * none of its code reaches an APK: its regexes never run on Android.
 */
internal fun Project.shippedSources(): ConfigurableFileTree =
    fileTree(rootDir) {
        include(*SHIPPED_SOURCES)
        exclude(PRUNED_DIRECTORIES)
        exclude(PC_ONLY_MODULES.map { it.removePrefix(":").replace(':', '/') + "/**" })
    }

/** Kotlin sources that run on a device: every module's main code and its build-type variants. */
private val SHIPPED_SOURCES = arrayOf("*/src/main/**/*.kt", "*/src/debug/**/*.kt", "*/src/release/**/*.kt")

/** Projects whose code never runs on a device, by Gradle path. */
private val PC_ONLY_MODULES = listOf(EVAL_PATH)

/** Generated or tool-owned directories that formatting never looks into. */
private val PRUNED_DIRECTORIES = listOf("**/build/**", "**/.gradle/**", "**/.kotlin/**", ".git/**")
