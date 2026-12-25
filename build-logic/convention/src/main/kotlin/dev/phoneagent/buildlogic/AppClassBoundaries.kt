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

private const val SIGN_IN = "dev.phoneagent.app.model.chatgpt"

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
 * The classes outside `app.model.chatgpt` that use the app's ChatGPT sign-in, with their nested ones:
 * the model services that make it, testing and saving a plan's model, a task's gate, the attempts to
 * sign in and out, and the ChatGPT part of the settings page.
 */
private val SIGN_IN_USERS =
    listOf(
        "dev.phoneagent.app.model.ModelServices",
        "dev.phoneagent.app.model.ModelServicesKt",
        "dev.phoneagent.app.model.SignInEnded",
        "dev.phoneagent.app.model.setup.PlanOutcome",
        "dev.phoneagent.app.model.setup.PlanSetup",
        "dev.phoneagent.app.signin.AppSignIns",
        "dev.phoneagent.app.signin.AppSignInsKt",
        "dev.phoneagent.app.task.SignInGateKt",
        "dev.phoneagent.app.ui.settings.PlanActions",
        "dev.phoneagent.app.ui.settings.PlanPage",
        "dev.phoneagent.app.ui.settings.PlanSectionKt",
        "dev.phoneagent.app.ui.settings.PlanTextKt",
        "dev.phoneagent.app.ui.settings.PlanViewModel",
        "dev.phoneagent.app.ui.settings.PlanViewModelKt",
    )

/**
 * `:app`'s boundaries around the built-in adb client and the phone setup, which is setup code that
 * must never be reachable from a tool or the agent (AGENTS.md §3.4; core's PackageDependencyTest
 * keeps core's side), and around the ChatGPT sign-in, whose tokens are for model requests only:
 * - `core.adb` only from the launch package `app.adb` and the debug self-check;
 * - `app.adb` only from the application class (it starts automatic launches), the setup package
 *   `app.setup` (it reads the pairing and the launches, and asks for a launch) and the self-check,
 *   so a further package that hands on what `app.adb` gives must be added here too;
 * - `app.setup` only from the setup screens `ui.setup` and the activity that shows them (ADR
 *   2026-11-14-onboarding): it will write secure settings;
 * - `ui.setup` only from that activity, so no other class reaches the setup through a named class
 *   of the screens either. A capability handed on as a function value, an interface or a
 *   CompositionLocal names no class of the setup: review keeps that out (code-review skill);
 * - `core.model.chatgpt` only from the app's sign-in package `app.model.chatgpt`;
 * - `app.model.chatgpt` only from the classes listed in [SIGN_IN_USERS], so a further one that wants
 *   the sign-in must be added here. The check keeps every other class from asking for a token
 *   through the sign-in's own classes. It does not keep a listed class from it, nor a class that
 *   opens the sealed records itself (`app.model.credential`) or puts a class name together at run
 *   time: review does.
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
            packages = listOf(SIGN_IN),
            classes = emptyList(),
        ),
        ClassBoundary(
            target = SIGN_IN,
            packages = emptyList(),
            classes = SIGN_IN_USERS,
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
