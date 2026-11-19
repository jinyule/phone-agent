package dev.phoneagent.core.session

import dev.phoneagent.core.testing.testKotlinFiles
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

/** S1: fixtures come from the generator only, and it never overwrites a published version. */
class FormatFixtureTest {
    @Test
    fun `the generator writes a new version directory with the fixture text`(
        @TempDir root: Path,
    ) {
        val written = FormatFixture.write(root)
        assertEquals(root.resolve("v1").resolve(FormatFixture.FILE), written)
        assertEquals(FormatFixture.text(), Files.readString(written))
    }

    @Test
    fun `the fixture of a later version carries that version in its directory and its header`(
        @TempDir root: Path,
    ) {
        val v2 =
            SessionCodec(
                migrations =
                    listOf(
                        object : SessionMigration {
                            override val fromVersion = 1

                            override fun migrate(envelope: JsonObject) = envelope
                        },
                    ),
                currentVersion = 2,
            )
        val written = FormatFixture.write(root, v2)
        assertEquals(root.resolve("v2").resolve(FormatFixture.FILE), written)
        val bytes = Files.readAllBytes(written)
        assertEquals(2, v2.decodeHeader(bytes.decodeToString().lineSequence().first()).version)
        val read = v2.read(bytes)
        assertEquals(2, read.header.version)
        assertEquals(SessionSamples.records, read.records)
    }

    @Test
    fun `the generator refuses a version directory that exists, even an empty one`(
        @TempDir root: Path,
    ) {
        Files.createDirectory(root.resolve("v1"))
        val error = assertThrows<IllegalStateException> { FormatFixture.main(arrayOf(root.toString())) }
        assertTrue("never rewritten" in error.message.orEmpty(), error.message)
        assertFalse(Files.exists(root.resolve("v1").resolve(FormatFixture.FILE)))
    }

    @Test
    fun `tests only read fixtures`() {
        val writers =
            testKotlinFiles()
                .filter { it.fileName.toString() !in GENERATOR_FILES }
                .filter { file ->
                    val text = file.readText()
                    "session-format" in text && WRITE_CALLS.any { it in text }
                }.map { it.fileName.toString() }
        assertEquals(emptyList<String>(), writers)
    }

    private companion object {
        val WRITE_CALLS = listOf("writeText(", "writeBytes(", "Files.write", "getenv(")
        val GENERATOR_FILES = setOf("FormatFixture.kt", "FormatFixtureTest.kt")
    }
}
