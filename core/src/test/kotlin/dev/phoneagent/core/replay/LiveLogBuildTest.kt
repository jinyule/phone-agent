package dev.phoneagent.core.replay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * The phone's build at a live import: `live.json` names the commit the APK was built from, and the
 * import refuses unless the `phoneagent.session-replay` convention found `core/src/main`, and the
 * files the app's own packages and labels come from, the same in it as in this checkout
 * ([LiveBuild]). The convention runs git, this test JVM does not: the cells give its findings as it
 * passes them. Its own test (`LiveBuildSourceTest` in build-logic) runs git on a real clone: a
 * change under `core/src/main` or to one of those files is counted, committed or not, and one under
 * `eval/` or `docs/` is not.
 */
class LiveLogBuildTest {
    @TempDir
    lateinit var temp: Path

    private val observeTap: Path = SnapshotMode.fixtures.resolve("observe-tap")

    private fun refusal(
        dir: Path,
        build: LiveBuild?,
    ): String =
        try {
            LiveLogSource.load(dir, NAME, KEYS, build, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the cell checks.
            refused.message.orEmpty()
        }

    /** The cells of [cells] (the text the refusal must hold, and the import) whose refusal lacks it. */
    private fun missed(cells: Map<String, Pair<String, () -> String>>): Map<String, String> =
        cells
            .mapValues { (_, cell) -> cell.second() }
            .filter { (name, refused) -> cells.getValue(name).first !in refused }

    @Test
    fun `the same core and owners are imported, and other ones, commit, an unknown commit or no check refused`() {
        val differ = "the phone's build and this checkout differ in core/src/main (changed files: 2): "
        val cells =
            mapOf(
                "the same core" to ("loaded" to { refusal(pulledFixture(temp, observeTap), SAME_BUILD) }),
                "two files of core differ" to
                    (
                        differ + "the requests derived from the log may not be the ones the phone sent: $ELSEWHERE" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(PULLED_COMMIT, 2, 0)) }
                    ),
                "one file of core differs" to
                    (
                        "the phone's build and this checkout differ in core/src/main (changed files: 1): the " +
                            "requests derived from the log may not be the ones the phone sent: $ELSEWHERE" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(PULLED_COMMIT, 1, 0)) }
                    ),
                "a file the app's owners come from differs" to
                    (
                        "the app's own packages or labels may have changed since live.json's commit (changed " +
                            "files they come from: 1): the screens nobody judged would be judged with this " +
                            "checkout's, not the phone's: $ELSEWHERE" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(PULLED_COMMIT, 0, 1)) }
                    ),
                "core and the owners both differ" to
                    (
                        "the phone's build and this checkout differ in core/src/main (changed files: 3): the " +
                            "requests derived from the log may not be the ones the phone sent: $ELSEWHERE; the " +
                            "app's own packages or labels may have changed since live.json's commit (changed files " +
                            "they come from: 2): the screens nobody judged would be judged with this checkout's, " +
                            "not the phone's: $ELSEWHERE" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(PULLED_COMMIT, 3, 2)) }
                    ),
                "a file the app's owners come from not in the checkout" to
                    (
                        "the files the app's own packages and labels come from are not all in this checkout" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(PULLED_COMMIT, 0, null)) }
                    ),
                "another commit checked" to
                    (
                        "the convention checked another commit than live.json's" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(OTHER, 0, 0)) }
                    ),
                "a commit not in the clone" to
                    (
                        "live.json's commit is not a commit of this clone: fetch it" to
                            { refusal(pulledFixture(temp, observeTap), LiveBuild(PULLED_COMMIT, null, null)) }
                    ),
                "nothing checked" to
                    (
                        "the phone's build is not checked: the phoneagent.session-replay convention" to
                            { refusal(pulledFixture(temp, observeTap), null) }
                    ),
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    @Test
    fun `live json without its commit, or with one that is not a full commit, is refused`() {
        val line = "    \"commit\": \"$PULLED_COMMIT\",\n"
        val notFull = "live.json: commit: not a full commit (40 lowercase hex digits, a SHA-1)"
        val sha256 = "ab".repeat(32)
        val cells =
            mapOf(
                "missing" to
                    (
                        "live.json: commit: missing" to
                            { refusal(pulledFixture(temp, observeTap, manifestText = { it.replace(line, "") }), null) }
                    ),
                "short" to
                    (
                        notFull to {
                            val short = { text: String -> text.replace(PULLED_COMMIT, PULLED_COMMIT.take(12)) }
                            refusal(pulledFixture(temp, observeTap, manifestText = short), SAME_BUILD)
                        }
                    ),
                "upper case" to
                    (
                        notFull to {
                            val upper = { text: String -> text.replace(PULLED_COMMIT, PULLED_COMMIT.uppercase()) }
                            refusal(pulledFixture(temp, observeTap, manifestText = upper), SAME_BUILD)
                        }
                    ),
                "a SHA-256 commit" to
                    (
                        notFull to {
                            val long = { text: String -> text.replace(PULLED_COMMIT, sha256) }
                            refusal(pulledFixture(temp, observeTap, manifestText = long), LiveBuild(sha256, 0, 0))
                        }
                    ),
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    @Test
    fun `live json gives its commit on the one line the convention reads`() {
        // The convention's pattern (LiveBuildSource in build-logic), copied: the two must agree.
        val line = Regex("^ {4}\"commit\": \"([0-9a-f]{40})\",?$", RegexOption.MULTILINE)
        val commits = listOf(PULLED_COMMIT, "ab".repeat(20))
        // A field of that name further in is not the one.
        val packages = mapOf("commit" to OTHER)
        val read =
            commits.map { commit ->
                val dir =
                    pulledFixture(temp, observeTap, manifest = { manifest ->
                        manifest.copy(commit = commit, device = manifest.device.copy(packages = packages))
                    })
                val text = dir.resolve(LiveLogSource.MANIFEST).readText()
                line.findAll(text).map { it.groupValues[1] }.toList()
            }
        assertEquals(commits.map { listOf(it) }, read)
    }

    private companion object {
        const val NAME = "web-cart"
        val KEYS = listOf("not-a-real-key")
        const val OTHER = "fedcba9876543210fedcba9876543210fedcba98"

        /** What the refusals of a build that differs from this checkout end with, a fixed text. */
        const val ELSEWHERE = "import in a checkout of live.json's commit"
    }
}
