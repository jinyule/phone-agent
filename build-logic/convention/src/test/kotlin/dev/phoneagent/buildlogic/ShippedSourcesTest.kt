package dev.phoneagent.buildlogic

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** What `verifyRegexPortability` reads: every module's device code, and nothing of `:eval`. */
class ShippedSourcesTest {
    @TempDir
    lateinit var dir: File

    private fun write(
        path: String,
        text: String = "package p\n",
    ) {
        File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
    }

    private fun project(): Project = ProjectBuilder.builder().withProjectDir(dir.canonicalFile).build()

    /** The shipped files, relative to the root, with their text. */
    private fun shipped(): Map<String, String> =
        project().shippedSources().files.associate {
            it.relativeTo(dir.canonicalFile).invariantSeparatorsPath to it.readText()
        }

    @Test
    fun `main and build-type code of every module is read, eval's and tests are not`() {
        val read =
            listOf(
                "core/src/main/kotlin/C.kt",
                "app/src/main/kotlin/A.kt",
                "app/src/debug/kotlin/D.kt",
                "app/src/release/kotlin/R.kt",
                "privileged/src/main/kotlin/P.kt",
            )
        val skipped =
            listOf(
                "eval/src/main/kotlin/E.kt",
                "eval/src/debug/kotlin/E.kt",
                "core/src/test/kotlin/T.kt",
                "core/build/generated/G.kt",
            )
        (read + skipped).forEach { write(it) }
        assertEquals(read.toSet(), shipped().keys)
    }

    @Test
    fun `a regex Android reads differently is found in core, app and privileged, not in eval`() {
        val probe = "package p\n\nval word = Regex(\"\\\\bprobe\")\n"
        val modules = listOf("core/src/main", "app/src/debug", "privileged/src/main", "eval/src/main")
        modules.forEach { write("$it/kotlin/Probe.kt", probe) }
        val result = RegexPortability.check(shipped(), emptyList())
        assertEquals(
            listOf(
                "app/src/debug/kotlin/Probe.kt",
                "core/src/main/kotlin/Probe.kt",
                "privileged/src/main/kotlin/Probe.kt",
            ),
            result.findings
                .map { it.file }
                .distinct()
                .sorted(),
        )
    }
}
