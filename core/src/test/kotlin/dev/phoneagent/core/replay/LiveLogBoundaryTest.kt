package dev.phoneagent.core.replay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * The edges of what a live import reads (WP11 design §7.2): `live.json` in the one layout
 * [LiveManifest.encode] writes, so a duplicate field, a missing one (`device.apps` included) and
 * an empty object for one with defaults are refused at their first difference, and bytes that are
 * not UTF-8 where they start (a replacement character as such is a character); the import
 * directory and its files as they are, never through a link: the directory a directory, `live.json`
 * and `session.jsonl` regular files, `blobs/` a directory of regular files named by their SHA-256.
 */
class LiveLogBoundaryTest {
    @TempDir
    lateinit var temp: Path

    private val observeTap: Path = SnapshotMode.fixtures.resolve("observe-tap")

    /** A fixture with frames, so its import directory has `blobs/`. */
    private val pruned: Path = SnapshotMode.fixtures.resolve("prune-responses")

    private fun refusal(dir: Path): String =
        try {
            LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the test checks.
            refused.message.orEmpty()
        }

    /** The refusal of a `live.json` that differs from its canonical text first at [index] of [text]. */
    private fun notEncoded(
        dir: Path,
        text: String,
        index: Int,
    ): String {
        val lines = text.substring(0, index).split('\n')
        return "$NAME: not imported from $dir: ${LiveLogSource.MANIFEST} is not as this build writes it " +
            "(LiveManifest.encode), at line ${lines.size}, column ${lines.last().length + 1}"
    }

    /** observe-tap pulled with its `live.json` text changed by [edit]; the cell's refusal and the one it wants. */
    private fun manifestCell(
        edit: (String) -> String,
        at: (String) -> Int,
    ): Pair<String, String> {
        val dir = pulledFixture(temp, observeTap, manifestText = edit)
        val text = dir.resolve(LiveLogSource.MANIFEST).readText()
        return notEncoded(dir, text, at(text)) to refusal(dir)
    }

    @Test
    fun `live json with a field twice, a field missing or a default left out is refused where it differs`() {
        val pool = "\"pool\": \"tuning\""
        val apps = ",\n        \"apps\": []"
        val packages = "\"packages\": {}"
        val assembly = Regex("\"assembly\": \\{.*?\\n    }", RegexOption.DOT_MATCHES_ALL)
        val device = Regex("\"device\": \\{.*?\\n    }", RegexOption.DOT_MATCHES_ALL)
        val surface = "\"device\": {\"surface\": {\"displayId\": 7, \"kind\": \"AGENT\"}}"
        val cells =
            mapOf(
                // Codex a2-r1: the decoder kept the last one.
                "pool twice" to
                    manifestCell({ it.replace(pool, "\"pool\": \"heldout\",\n    $pool") }) { it.indexOf("heldout") },
                // Codex a2-r1: device.apps (R4) has a default, and must be given all the same.
                "device.apps missing" to
                    manifestCell({ it.replace(apps, "") }) { it.indexOf(packages) + packages.length },
                // fix05 a2-r1 R2: assembly as an empty object, device with only its surface.
                "assembly empty, device only its surface" to
                    manifestCell({ it.replace(assembly, "\"assembly\": {}").replace(device, surface) }) {
                        it.indexOf("\"assembly\": {}") + "\"assembly\": {".length
                    },
            )
        assertEquals(cells.mapValues { it.value.first }, cells.mapValues { it.value.second })
    }

    @Test
    fun `an empty app list given as such is read`() {
        val text = pulledFixture(temp, observeTap).resolve(LiveLogSource.MANIFEST).readText()
        assertEquals(1, Regex("\"apps\": \\[]").findAll(text).count(), "observe-tap's live.json gives it")
        assertEquals("loaded", refusal(pulledFixture(temp, observeTap)))
    }

    private fun blobs(dir: Path): List<Path> = Files.list(dir.resolve(BLOBS)).use { it.toList().sorted() }

    /** [dir]'s [file] moved out of it, and a link to it put in its place. */
    private fun linked(
        dir: Path,
        file: String,
    ): Path {
        val target = Files.move(dir.resolve(file), Files.createTempDirectory(temp, "elsewhere-").resolve(file))
        Files.createSymbolicLink(dir.resolve(file), target)
        return dir
    }

    @Test
    fun `a link or a file of another type in the import directory is refused`() {
        val notRegular = "is not a regular file (a link or another type)"
        val notDirectory = "blobs is not a directory (a link or another type)"
        val notBlobs = "holds entries that are not blob files (regular files named by their SHA-256): 1"
        val cells =
            mapOf(
                "blobs a plain file" to (
                    notDirectory to {
                        pulledFixture(temp, observeTap).also { it.resolve(BLOBS).writeText("synthetic") }
                    }
                ),
                "blobs a link to a directory" to (notDirectory to { linked(pulledFixture(temp, pruned), BLOBS) }),
                "live.json a link" to
                    ("live.json $notRegular" to { linked(pulledFixture(temp, observeTap), LiveLogSource.MANIFEST) }),
                "session.jsonl a link" to
                    ("session.jsonl $notRegular" to { linked(pulledFixture(temp, observeTap), ReplayFiles.SESSION) }),
                "session.jsonl a directory" to
                    (
                        "session.jsonl $notRegular" to {
                            pulledFixture(temp, observeTap).also {
                                Files.delete(it.resolve(ReplayFiles.SESSION))
                                Files.createDirectory(it.resolve(ReplayFiles.SESSION))
                            }
                        }
                    ),
                "a blob a link" to
                    (
                        "blobs $notBlobs" to {
                            pulledFixture(temp, pruned).also { linked(it.resolve(BLOBS), blobs(it).first().name) }
                        }
                    ),
                "a blob a directory" to
                    (
                        "blobs $notBlobs" to {
                            pulledFixture(temp, pruned).also {
                                val blob = blobs(it).first()
                                Files.delete(blob)
                                Files.createDirectory(blob)
                            }
                        }
                    ),
                "a blob not named by a hash" to
                    (
                        "blobs $notBlobs" to {
                            pulledFixture(temp, pruned).also {
                                it.resolve(BLOBS).resolve("synthetic-name").writeText("synthetic")
                            }
                        }
                    ),
            )
        val got = cells.mapValues { (_, cell) -> refusal(cell.second()) }
        val missed = got.filter { (name, refused) -> cells.getValue(name).first !in refused }
        assertEquals(emptyMap<String, String>(), missed)
        val echoed = got.filterValues { "synthetic-name" in it }.keys
        assertEquals(emptySet<String>(), echoed, "a name is never echoed")
    }

    @Test
    fun `an import directory that is a link is refused, not followed`() {
        val link = Files.createSymbolicLink(temp.resolve("linked-import"), pulledFixture(temp, observeTap))
        val want = "$NAME: not imported from $link: the import directory is not a directory (a link or another type)"
        assertEquals(want, refusal(link))
    }

    @Test
    fun `live json that is not UTF-8 is refused where the bad bytes start, and a replacement character is read`() {
        // Each cell's bytes take the place of MARK in the description; the column is MARK's.
        val cells =
            mapOf(
                "a byte UTF-8 never has" to bytes(0xFF),
                "an overlong slash" to bytes(0xC0, 0xAF),
                "an encoded surrogate" to bytes(0xED, 0xA0, 0x80),
                "a sequence cut short" to bytes(0xE4, 0xB8),
            )
        val got =
            cells.mapValues { (_, bad) ->
                val dir =
                    pulledFixture(temp, observeTap, manifest = { it.copy(description = "a synthetic $MARK session") })
                val file = dir.resolve(LiveLogSource.MANIFEST)
                val text = file.readText()
                val lines = text.substring(0, text.indexOf(MARK)).split('\n')
                val raw = file.readBytes()
                val at = text.substring(0, text.indexOf(MARK)).encodeToByteArray().size
                file.writeBytes(raw.copyOfRange(0, at) + bad + raw.copyOfRange(at + MARK.length, raw.size))
                val want =
                    "$NAME: not imported from $dir: ${LiveLogSource.MANIFEST} is not UTF-8, " +
                        "at line ${lines.size}, column ${lines.last().length + 1}"
                want to refusal(dir)
            }
        assertEquals(emptyMap<String, Pair<String, String>>(), got.filterValues { (want, refused) -> want != refused })
        val replacement = Char(REPLACEMENT).toString()
        val read =
            pulledFixture(temp, observeTap, manifest = { it.copy(description = "a synthetic $replacement session") })
        assertEquals("loaded", refusal(read), "U+FFFD written as UTF-8 is a character like any other")
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private companion object {
        const val BLOBS = ReplayFiles.BLOBS
        const val NAME = "web-cart"
        val KEYS = listOf("not-a-real-key")

        /** Where a cell's bytes go in the description. */
        const val MARK = "SYNTHETICMARK"

        /** U+FFFD, the replacement character. */
        const val REPLACEMENT = 0xFFFD
    }
}
