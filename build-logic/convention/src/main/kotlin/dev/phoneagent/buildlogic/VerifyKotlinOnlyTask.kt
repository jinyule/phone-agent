package dev.phoneagent.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register

/** Fails when [sources] holds any file: each is a Java source that detekt would not read. */
@CacheableTask
abstract class VerifyKotlinOnlyTask : DefaultTask() {
    /** Java sources under [root]'s `src` ([javaSources]). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** The project directory; findings name files by their path relative to it. */
    @get:Internal
    abstract val root: DirectoryProperty

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun verify() {
        val base = root.get().asFile
        val found = sources.files.map { it.relativeTo(base).invariantSeparatorsPath }.sorted()
        if (found.isNotEmpty()) {
            throw GradleException(
                "Java sources, which detekt does not read (ADR 2026-11-14-onboarding, decision 3):\n" +
                    found.joinToString("\n") { "  $it" } +
                    "\nWrite them in Kotlin.",
            )
        }
        marker.get().asFile.writeText("no Java sources\n")
    }
}

/**
 * Every `.java` file under the project's `src`, in any source set and any of its directories. AIDL's
 * generated Java is under `build`, not here.
 */
internal fun Project.javaSources(): ConfigurableFileTree = fileTree("src") { include("**/*.java") }

/**
 * `verifyKotlinOnly` (part of `check`): the project has no Java sources ([javaSources]). Applied to
 * `:app` and to `:privileged`, which is linked into the app and runs in its process. detekt reads
 * only Kotlin, so a Java file would escape its rules, `ForbiddenMethodCall/secureSettings` among
 * them: only `SecureSettings.kt` may write settings.
 */
internal fun Project.verifyKotlinOnly() {
    val verify =
        tasks.register<VerifyKotlinOnlyTask>("verifyKotlinOnly") {
            description = "Fails when a Java source, which detekt does not read, is under src."
            group = "verification"
            sources.from(javaSources())
            root.set(layout.projectDirectory)
            marker.set(layout.buildDirectory.file("kotlin-only/verified"))
        }
    tasks.matching { it.name == "check" }.configureEach { dependsOn(verify) }
}
