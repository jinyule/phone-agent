package dev.phoneagent.buildlogic

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * `verify<Variant>SettingsWriters` over classes written here: the variant's own classes may hold
 * the settings writer, the jars of the modules it links may not.
 */
class VerifySettingsWritersTaskTest {
    @TempDir
    lateinit var dir: File

    /** The app's AndroidSecureSettings, compiled from SecureSettings.kt, writing a setting. */
    private val writer =
        caller(SETTINGS_WRITER, "android/provider/Settings\$Secure", "putString", source = "SecureSettings.kt")

    private val appPresent = caller("dev/phoneagent/app/Present", "java/lang/Object", "hashCode")
    private val privilegedPresent = caller("dev/phoneagent/privileged/Present", "java/lang/Object", "hashCode")

    /** Runs the task over [app] as the variant's class directory and [modules] as one module's jar. */
    private fun verify(
        app: List<CompiledClass>,
        modules: List<CompiledClass>,
    ): String {
        val classes = File(dir, "classes")
        for (cls in app) File(classes, "${cls.name}.class").apply { parentFile.mkdirs() }.writeBytes(cls.bytes)
        val jar = File(dir, "module.jar")
        JarOutputStream(jar.outputStream()).use { out ->
            for (cls in modules) {
                out.putNextEntry(JarEntry("${cls.name}.class"))
                out.write(cls.bytes)
                out.closeEntry()
            }
        }
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val marker = File(dir, "out/verified.txt").apply { parentFile.mkdirs() }
        val task =
            project.tasks
                .register("verifyDebugSettingsWriters", VerifySettingsWritersTask::class.java) {
                    classDirs.add(project.layout.projectDirectory.dir("classes"))
                    moduleJars.from(jar)
                    required.set(listOf("dev.phoneagent.app", "dev.phoneagent.privileged"))
                    this.marker.set(marker)
                }.get()
        task.verify()
        return marker.readText()
    }

    @Test
    fun aModulesClassNamedAndCompiledAsTheWritersIsNotTheWriter() {
        // A file of a linked module that declares package dev.phoneagent.app.setup, is named
        // SecureSettings.kt, and names a class into AndroidSecureSettings in backticks.
        val spoof =
            caller(
                "$SETTINGS_WRITER\$X",
                "android/provider/Settings\$Secure",
                "putLong",
                source = "SecureSettings.kt",
            )
        val failure =
            assertThrows<GradleException> { verify(listOf(writer, appPresent), listOf(privilegedPresent, spoof)) }
        assertEquals(
            "Only AndroidSecureSettings writes settings (ADR 2026-11-14-onboarding, decision 3):\n" +
                "  dev.phoneagent.app.setup.AndroidSecureSettings\$X calls android.provider.Settings\$Secure.putLong",
            failure.message,
        )
    }

    @Test
    fun theAppsOwnWriterPasses() {
        assertEquals("3 classes checked\n", verify(listOf(writer, appPresent), listOf(privilegedPresent)))
    }
}
