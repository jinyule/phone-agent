package dev.phoneagent.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.CommonExtension
import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.api.variant.HostTestBuilder
import dev.detekt.gradle.Detekt
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/**
 * Android application (`:app`): Compose, version from gradle.properties, strict lint, and unit
 * tests for every build type: AGP only creates them for the tested one (debug) by default. The
 * release ones run only the release checks ([runOnlyReleaseChecksOnRelease]). Each variant's
 * classes are checked against [APP_CLASS_BOUNDARIES] and, with the project modules they link, for
 * settings writers ([verifySettingsWriters]); the sources are Kotlin only ([verifyKotlinOnly]).
 */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            pluginManager.apply("com.android.application")
            pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
            pluginManager.apply(QualityConventionPlugin::class.java)
            androidLintHoldsInJvmIntellijLock()

            val version = AppVersion.parse(providers.gradleProperty("phoneagent.versionName").get())
            extensions.configure<ApplicationExtension> {
                configureAndroidCommon(this)
                defaultConfig {
                    targetSdk = Sdk.TARGET
                    versionCode = version.versionCode
                    versionName = version.versionName
                }
                buildFeatures {
                    compose = true
                }
                testOptions {
                    unitTests.isIncludeAndroidResources = true
                }
            }
            extensions.configure<ApplicationAndroidComponentsExtension> {
                beforeVariants { variant ->
                    variant.hostTests[HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
                }
                onVariants { variant ->
                    verifyClassBoundaries(variant)
                    verifySettingsWriters(variant)
                }
            }
            configureKotlinAndroid(explicitApi = false)
            configureRobolectricJvm()
            runOnlyReleaseChecksOnRelease()
            unitTestsReadTheSources()
            resolveModuleJavaInDetekt()
            verifyKotlinOnly()
        }
}

/**
 * Contract: the app's unit tests that read sources as text (the architecture rules: who uses the
 * computer's protocol, what gives a task the app's own packages and labels, where the app's names
 * are defined) run again when what they read changes. The app's production Kotlin sources
 * (`src/main`, `src/debug`, `src/release`) and the `values*` resources of every module's source
 * sets are inputs of each of its unit test tasks, by path relative to their tree. Without them a
 * change to the release sources alone, or to resources not merged into the variant tested, changes
 * nothing the debug tests run against, and the task is up to date or taken from the cache.
 */
private fun Project.unitTestsReadTheSources() {
    val sources = fileTree("src") { include("main/**/*.kt", "debug/**/*.kt", "release/**/*.kt") }
    val resources = fileTree(isolated.rootProject.projectDirectory) { include("*/src/*/res/values*/**") }
    tasks.withType<Test>().configureEach {
        inputs
            .files(sources)
            .withPropertyName("productionSources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        inputs
            .files(resources)
            .withPropertyName("valuesResources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

/**
 * Contract: the release variant's unit tests only check how release differs from debug (that no
 * debug-only entry point ships); every other test runs on debug only, so the Robolectric suite
 * does not run twice. `testReleaseUnitTest` runs the `<namespace>.release` package
 * (`src/testRelease`) and nothing else, and fails when that package holds no test.
 */
private fun Project.runOnlyReleaseChecksOnRelease() {
    val android = extensions.getByType<ApplicationExtension>()
    tasks.withType<Test>().configureEach {
        if (name == RELEASE_UNIT_TESTS) {
            // Read when the task is configured: the module's build script has set it by then.
            val namespace = checkNotNull(android.namespace) { "the app module sets android.namespace" }
            filter {
                includeTestsMatching("$namespace.release.*")
                isFailOnNoMatchingTests = true
            }
        }
    }
}

private const val RELEASE_UNIT_TESTS = "testReleaseUnitTest"

/**
 * Android library (`:privileged`): explicit API like `:core`, strict lint. Its code is linked into
 * the app and runs with the app's grants, so its sources are Kotlin only too ([verifyKotlinOnly]).
 */
class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project): Unit =
        with(target) {
            pluginManager.apply("com.android.library")
            pluginManager.apply(QualityConventionPlugin::class.java)
            androidLintHoldsInJvmIntellijLock()

            extensions.configure<LibraryExtension> {
                configureAndroidCommon(this)
                lint.targetSdk = Sdk.TARGET
            }
            configureKotlinAndroid(explicitApi = true)
            configureRobolectricJvm()
            resolveModuleJavaInDetekt()
            verifyKotlinOnly()
        }
}

private fun configureAndroidCommon(android: CommonExtension) {
    android.compileSdk = Sdk.COMPILE
    android.defaultConfig.minSdk = Sdk.MIN
    android.compileOptions.sourceCompatibility = JavaVersion.toVersion(JVM_TARGET)
    android.compileOptions.targetCompatibility = JavaVersion.toVersion(JVM_TARGET)
    android.lint.apply {
        abortOnError = true
        warningsAsErrors = true
        checkReleaseBuilds = true
        error += "HardcodedText"
        // Dependency freshness is Dependabot's job; targetSdk lags compileSdk on purpose (Sdk.TARGET).
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion", "NewerVersionAvailable", "OldTargetApi")
    }
}

/**
 * The JVM of the module's unit tests. Contract: its heap is [ROBOLECTRIC_HEAP], for one JVM that
 * runs all of a module's tests. What stays live in `:app`'s: about 40-45 MiB for each Robolectric
 * sandbox (one per combination of SDK, graphics mode and instrumented packages), about 56 MiB for
 * Konsist's cache of the sources; at most about 390 MB in all after a full collection. When the
 * lowest level after a collection in the last fifth of a whole run passes about 440 MB, look for
 * what the tests keep alive; do not raise the heap.
 */
private fun Project.configureRobolectricJvm() {
    tasks.withType<Test>().configureEach {
        maxHeapSize = ROBOLECTRIC_HEAP
        // Robolectric (SDK 36 sandbox) reaches into FileDescriptor internals on JDK 21+.
        jvmArgs(
            "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED",
            "--enable-native-access=ALL-UNNAMED",
        )
    }
}

private const val ROBOLECTRIC_HEAP = "768m"

private fun Project.configureKotlinAndroid(explicitApi: Boolean) {
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(JVM_TARGET.toString()))
            allWarningsAsErrors.set(true)
            // Production sources only; test sources keep implicit visibility.
            if (explicitApi && !name.contains("Test")) freeCompilerArgs.add("-Xexplicit-api=strict")
        }
    }
}

/**
 * detekt's Android tasks take their classpath from the variant's Kotlin compile task, whose
 * `libraries` leave out the Java the module compiles itself (AIDL stubs): Kotlin reads that Java as
 * sources. Without javac's output, code touching those types is analysed unresolved and the
 * type-resolution rules skip it silently. So each `detekt<Variant>` gets the same libraries plus
 * that output; `:privileged:verifyDetektCanary` fails if the AIDL types stop resolving.
 */
private fun Project.resolveModuleJavaInDetekt() {
    tasks.withType<Detekt>().configureEach {
        val variant = name.removePrefix("detekt")
        val kotlinc = "compile${variant}Kotlin"
        val javac = "compile${variant}JavaWithJavac"
        if (kotlinc in tasks.names && javac in tasks.names) {
            classpath.setFrom(
                tasks.named<KotlinCompile>(kotlinc).map { it.libraries },
                tasks.named<JavaCompile>(javac).flatMap { it.destinationDirectory },
            )
        }
    }
}
