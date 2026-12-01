package dev.phoneagent.app.testing

import org.junit.Assert.assertEquals
import java.nio.file.Files
import java.nio.file.Path

/**
 * Golden files of model-visible text the app adds (engineering-baseline §3.1 L3), compared byte for
 * byte, by the rules of core's `Golden`: the file holds the text and one newline; tests only
 * compare. On a mismatch, or when the golden is missing, the actual text is written to
 * `app/build/prompt-surface-actual/<path>` and the test fails; accepting it is a separate step after
 * reviewing the diff ([ACCEPT], which the failure message prints).
 */
internal object AppGolden {
    private const val EXPECTED = "src/test/resources/prompt-surface"
    private val actualRoot: Path = Path.of("build/prompt-surface-actual")

    /** The acceptance step, run from the repository root after reviewing the actual files. */
    const val ACCEPT: String = "cp -R app/build/prompt-surface-actual/. app/src/test/resources/prompt-surface/"

    /**
     * Compares [text] with the golden at [path] under the app's `src/test/resources/prompt-surface`;
     * a mismatch leaves the actual file under [actualDir].
     */
    fun assertMatches(
        path: String,
        text: String,
        actualDir: Path = actualRoot,
    ) {
        val actual = text + "\n"
        val expectedFile = Path.of(EXPECTED, path)
        val expected = if (Files.exists(expectedFile)) Files.readString(expectedFile) else null
        val kept = actualDir.resolve(path)
        if (expected == actual) {
            Files.deleteIfExists(kept)
            return
        }
        Files.createDirectories(kept.parent)
        Files.writeString(kept, actual)
        val what = if (expected == null) "is missing" else "differs"
        assertEquals(
            "golden app/$EXPECTED/$path $what; the actual file is app/$kept. " +
                "Review it, then accept from the repository root: $ACCEPT",
            expected,
            actual,
        )
    }
}
