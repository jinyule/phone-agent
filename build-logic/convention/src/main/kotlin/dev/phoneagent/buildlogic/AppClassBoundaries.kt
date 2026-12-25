package dev.phoneagent.buildlogic

import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.ScopedArtifacts
import org.gradle.api.Project
import org.gradle.kotlin.dsl.register

private const val SELF_CHECK = "dev.phoneagent.app.debug.AdbSelfCheck"

/** The classes compiled from the debug adb self-check, `AdbSelfCheck.kt`, that use the adb client. */
private val SELF_CHECK_CLASSES = listOf(SELF_CHECK, "${SELF_CHECK}Kt")

private const val SETUP = "dev.phoneagent.app.setup"

private const val SETUP_SCREENS = "dev.phoneagent.app.ui.setup"

/**
 * The classes compiled from `MainActivity.kt`, the activity that shows the setup screens: its own,
 * the file's, and the file's Compose singletons, where Kotlin puts the composable lambdas that
 * capture nothing. Compose singletons of any other file are not among them.
 */
private val ACTIVITY_CLASSES =
    listOf(
        "dev.phoneagent.app.MainActivity",
        "dev.phoneagent.app.MainActivityKt",
        "dev.phoneagent.app.ComposableSingletons\$MainActivityKt",
    )

/**
 * `:app`'s boundaries around the built-in adb client and the phone setup, which is setup code that
 * must never be reachable from a tool or the agent (AGENTS.md §3.4; core's PackageDependencyTest
 * keeps core's side), and around the ChatGPT sign-in, whose tokens only model requests may carry:
 * - `core.adb` only from the launch package `app.adb` and the debug self-check;
 * - `app.adb` only from the application class (it starts automatic launches), the setup package
 *   `app.setup` (it reads the pairing and the launches, and asks for a launch) and the self-check,
 *   so a further package that hands on what `app.adb` gives must be added here too;
 * - `app.setup` only from the setup screens `ui.setup` and the activity that shows them (ADR
 *   2026-11-14-onboarding): it will write secure settings;
 * - `ui.setup` only from that activity, so no other class reaches the setup through a named class
 *   of the screens either. A capability handed on as a function value, an interface or a
 *   CompositionLocal names no class of the setup: review keeps that out (code-review skill);
 * - `core.model.chatgpt` only from the app's sign-in package `app.model.chatgpt`.
 */
internal val APP_CLASS_BOUNDARIES: List<ClassBoundary> =
    listOf(
        ClassBoundary(
            target = "dev.phoneagent.core.adb",
            packages = listOf("dev.phoneagent.app.adb"),
            classes = SELF_CHECK_CLASSES,
        ),
        ClassBoundary(
            target = "dev.phoneagent.app.adb",
            packages = listOf(SETUP),
            classes = listOf("dev.phoneagent.app.PhoneAgentApplication") + SELF_CHECK_CLASSES,
        ),
        ClassBoundary(
            target = SETUP,
            packages = listOf(SETUP_SCREENS),
            classes = ACTIVITY_CLASSES,
        ),
        ClassBoundary(
            target = SETUP_SCREENS,
            packages = emptyList(),
            classes = ACTIVITY_CLASSES,
        ),
        ClassBoundary(
            target = "dev.phoneagent.core.model.chatgpt",
            packages = listOf("dev.phoneagent.app.model.chatgpt"),
            classes = emptyList(),
        ),
    )

/**
 * `verify<Variant>ClassBoundaries` for each variant (part of `check`): [APP_CLASS_BOUNDARIES] over
 * the variant's compiled classes.
 */
internal fun Project.verifyClassBoundaries(variant: ApplicationVariant) {
    val verify =
        tasks.register<VerifyClassBoundariesTask>(
            "verify${variant.name.replaceFirstChar(Char::uppercase)}ClassBoundaries",
        ) {
            description =
                "Fails when a ${variant.name} class references adb, the setup or the sign-in from outside their packages."
            group = "verification"
            boundaries.set(APP_CLASS_BOUNDARIES)
            marker.set(layout.buildDirectory.file("class-boundaries/${variant.name}.txt"))
        }
    variant.artifacts
        .forScope(ScopedArtifacts.Scope.PROJECT)
        .use(verify)
        .toGet(ScopedArtifact.CLASSES, VerifyClassBoundariesTask::classJars, VerifyClassBoundariesTask::classDirs)
    tasks.matching { it.name == "check" }.configureEach { dependsOn(verify) }
}
