package dev.phoneagent.buildlogic

import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.ScopedArtifacts
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register

/**
 * Fails when a class of one variant, or of a project module linked into it, writes settings
 * ([SettingsWriters.violations]). This is the gate for ADR 2026-11-14-onboarding, decision 3;
 * detekt's `ForbiddenMethodCall/secureSettings` only reports it earlier, and a `@Suppress` silences
 * that rule but not this check.
 */
@CacheableTask
abstract class VerifySettingsWritersTask : DefaultTask() {
    /** The variant's own compiled classes (AGP's project-scope `CLASSES`). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classDirs: ListProperty<Directory>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classJars: ListProperty<RegularFile>

    /**
     * The class jars of the project modules on the variant's runtime classpath; no library's. None
     * of their classes may write settings, whatever its name.
     */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val moduleJars: ConfigurableFileCollection

    /** Dotted packages that must hold at least one scanned class. */
    @get:Input
    abstract val required: ListProperty<String>

    @get:OutputFile
    abstract val marker: RegularFileProperty

    @TaskAction
    fun verify() {
        val app = ClassBoundaries.read(classDirs.get().map { it.asFile }, classJars.get().map { it.asFile })
        val modules = ClassBoundaries.read(emptyList(), moduleJars.files.toList())
        val violations = SettingsWriters.violations(app, modules, required.get())
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Only AndroidSecureSettings writes settings (ADR 2026-11-14-onboarding, decision 3):\n" +
                    violations.joinToString("\n") { "  $it" },
            )
        }
        marker.get().asFile.writeText("${app.size + modules.size} classes checked\n")
    }
}

private val ARTIFACT_TYPE = Attribute.of("artifactType", String::class.java)

/**
 * `verify<Variant>SettingsWriters` for each variant (part of `check`): the variant's classes and
 * those of the project modules it links (`:core`, `:privileged`), whose code runs in the app's
 * process with its grants. Libraries are not scanned.
 */
internal fun Project.verifySettingsWriters(variant: ApplicationVariant) {
    val modules =
        variant.runtimeConfiguration.incoming
            .artifactView {
                componentFilter { it is ProjectComponentIdentifier }
                attributes { attribute(ARTIFACT_TYPE, "android-classes-jar") }
            }.files
    val verify =
        tasks.register<VerifySettingsWritersTask>(
            "verify${variant.name.replaceFirstChar(Char::uppercase)}SettingsWriters",
        ) {
            description = "Fails when a ${variant.name} class other than AndroidSecureSettings writes settings."
            group = "verification"
            moduleJars.from(modules)
            required.set(listOf("dev.phoneagent.app", "dev.phoneagent.privileged"))
            marker.set(layout.buildDirectory.file("settings-writers/${variant.name}.txt"))
        }
    variant.artifacts
        .forScope(ScopedArtifacts.Scope.PROJECT)
        .use(verify)
        .toGet(ScopedArtifact.CLASSES, VerifySettingsWritersTask::classJars, VerifySettingsWritersTask::classDirs)
    tasks.matching { it.name == "check" }.configureEach { dependsOn(verify) }
}
