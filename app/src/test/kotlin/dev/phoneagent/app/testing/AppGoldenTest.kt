package dev.phoneagent.app.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * The app's goldens follow core's rules (core `GoldenTest`; WP14 r1 B-S10): compared byte for
 * byte, trailing newlines included, and tests never write them: a mismatch fails and leaves the
 * actual text under the build directory for review.
 */
class AppGoldenTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val path = "agent-display/reasons.expected.txt"
    private val golden = Path.of("src/test/resources/prompt-surface", path)

    /** The text the golden holds: the file without its one final newline. */
    private val text = golden.readText().removeSuffix("\n")

    private fun actualDir(): Path = temp.newFolder("actual").toPath()

    @Test
    fun theUnchangedTextMatches() {
        val actual = actualDir()
        AppGolden.assertMatches(path, text, actual)
        assertTrue("nothing is kept for a match", Files.notExists(actual.resolve(path)))
    }

    @Test
    fun oneMoreTrailingNewlineIsAMismatch() {
        val failure = runCatching { AppGolden.assertMatches(path, text + "\n", actualDir()) }.exceptionOrNull()
        assertTrue("a trailing newline changes the bytes: $failure", failure is AssertionError)
    }

    @Test
    fun aDroppedLastCharacterIsAMismatch() {
        val failure = runCatching { AppGolden.assertMatches(path, text.dropLast(1), actualDir()) }.exceptionOrNull()
        assertTrue("a dropped last character changes the bytes: $failure", failure is AssertionError)
    }

    @Test
    fun aMismatchKeepsTheActualTextUnderBuildAndLeavesTheGoldenAlone() {
        val actual = actualDir()
        val before = golden.readText()
        val failure = runCatching { AppGolden.assertMatches(path, "not the reasons", actual) }.exceptionOrNull()

        assertTrue("a mismatch fails: $failure", failure is AssertionError)
        val message = failure!!.message.orEmpty()
        assertTrue(message, message.contains(actual.resolve(path).toString()))
        val accept = "cp -R app/build/prompt-surface-actual/. app/src/test/resources/prompt-surface/"
        assertTrue("the failure tells how to accept: $message", message.contains(accept))
        assertEquals("kept with the file's final newline", "not the reasons\n", actual.resolve(path).readText())
        assertEquals("the golden is untouched", before, golden.readText())
    }

    @Test
    fun noTestSourceWritesGoldensBack() {
        val switch = "PA_UPDATE" + "_GOLDEN"
        val offenders =
            Files.walk(Path.of("src/test/kotlin")).use { files ->
                files
                    .filter { it.toString().endsWith(".kt") && switch in it.readText() }
                    .map { it.fileName.toString() }
                    .toList()
            }
        assertEquals("tests only compare; accepting a golden is a separate step", emptyList<String>(), offenders)
    }
}
