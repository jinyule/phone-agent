package dev.phoneagent.app.testing

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/**
 * The files under the app's `src/test/kotlin/dev/phoneagent/core/testing` are copies of core's test
 * helpers of the same name, so that app tests can run core's real runtime (WP14 r2 B): each equals
 * its original in core byte for byte. A helper changes in core and is copied over unchanged; the
 * copies go once core shares its helpers as test fixtures.
 *
 * The originals are not inputs of the test task: this checks them only when the task really runs,
 * not when Gradle takes its result from the cache or calls it up to date (the merge gate runs with
 * `--rerun-tasks`).
 */
class CoreTestingCopiesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun everyCopyEqualsItsOriginalInCore() {
        assertEquals(
            "the copies; another one is added here too",
            listOf("FakeChatModel.kt", "FakeTool.kt", "InMemoryStoragePort.kt", "TestWire.kt"),
            names(COPIES),
        )
        assertEquals("copies that differ from core's", emptyList<String>(), differing(COPIES, ORIGINALS))
    }

    @Test
    fun aChangedByteAnAddedNewlineOrAMissingOriginalIsADifference() {
        val originals = temp.newFolder("originals").toPath()
        val copies = temp.newFolder("copies").toPath()
        Files.writeString(originals.resolve("Same.kt"), "same\n")
        Files.writeString(copies.resolve("Same.kt"), "same\n")
        Files.writeString(originals.resolve("Byte.kt"), "byte\n")
        Files.writeString(copies.resolve("Byte.kt"), "bytE\n")
        Files.writeString(originals.resolve("Newline.kt"), "newline\n")
        Files.writeString(copies.resolve("Newline.kt"), "newline\n\n")
        Files.writeString(copies.resolve("Missing.kt"), "only a copy\n")

        assertEquals(listOf("Byte.kt", "Missing.kt", "Newline.kt"), differing(copies, originals))
    }

    /** The files in [copies] that are not byte for byte the file of their name in [originals]. */
    private fun differing(
        copies: Path,
        originals: Path,
    ): List<String> =
        names(copies).filter { name ->
            val original = originals.resolve(name)
            val copy = Files.readAllBytes(copies.resolve(name))
            Files.notExists(original) || !copy.contentEquals(Files.readAllBytes(original))
        }

    private fun names(dir: Path): List<String> =
        Files.list(dir).use { files -> files.map { it.fileName.toString() }.sorted().toList() }
}

/** Relative to the app module, where its unit tests run. */
private val COPIES: Path = Path.of("src/test/kotlin/dev/phoneagent/core/testing")

private val ORIGINALS: Path = Path.of("../core/src/test/kotlin/dev/phoneagent/core/testing")
