package dev.phoneagent.core.replay

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The run's keys and the live import (WP11 design §7.2). `live.json` must be as
 * [LiveManifest.encode] writes it, so a key spelled with an escape JSON does not need is refused
 * there: the key check reads the raw texts, in the three spellings of [Credentials.redact], and
 * those are all the spellings a canonical file can give a value. After recording, every text file
 * of the staged fixture is scanned too, so a key that got past the import is not installed. The
 * recorder's checks are not a second copy of the import's: a value the run on the JVM makes (its
 * session id) can be the key, and only the recording holds it.
 */
class LiveLogKeysTest {
    @TempDir
    lateinit var temp: Path

    private val observeTap: Path = SnapshotMode.fixtures.resolve("observe-tap")

    private fun refusal(
        dir: Path,
        secrets: List<String> = KEYS,
    ): String =
        try {
            LiveLogSource.load(dir, NAME, secrets, SAME_BUILD, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the test checks.
            refused.message.orEmpty()
        }

    /** [value] as it appears inside a JSON string, without the quotes. */
    private fun escaped(value: String): String = JsonPrimitive(value).toString().drop(1).dropLast(1)

    /** Line and column (from 1) of [index] in [text], as `line L, column C`. */
    private fun position(
        text: String,
        index: Int,
    ): String {
        val lines = text.substring(0, index).split('\n')
        return "line ${lines.size}, column ${lines.last().length + 1}"
    }

    @Test
    fun `a key spelled with an escape JSON does not need is refused, and only where is named`() {
        // fix05 a2-r1 K1 (three fields) and Codex a2-r1's decoded key (the whole description).
        val cells =
            mapOf<String, (LiveManifest) -> LiveManifest>(
                "description" to { it.copy(description = "run with $MARK") },
                "the whole description" to { it.copy(description = MARK) },
                "device.build" to { it.copy(device = it.device.copy(build = MARK)) },
                "device.packages" to { it.copy(device = it.device.copy(packages = mapOf("com.tencent.mm" to MARK))) },
            )
        val got =
            cells.mapValues { (_, edit) ->
                val dir = pulledFixture(temp, observeTap, manifest = edit, manifestText = { it.replace(MARK, SPELLED) })
                val text = dir.resolve(LiveLogSource.MANIFEST).readText()
                assertTrue(SPELLED in text && KEY !in text, "the raw text does not hold the key as written")
                val refused = refusal(dir)
                val want =
                    "${LiveLogSource.NOT_IMPORTED}: ${LiveLogSource.MANIFEST} is not as this build writes it " +
                        "(LiveManifest.encode), at ${position(text, text.indexOf(SPELLED))}"
                assertFalse(KEY.drop(1) in refused, refused)
                if (refused == want) "as wanted" else refused
            }
        assertEquals(cells.mapValues { "as wanted" }, got)
    }

    @Test
    fun `a key with a quote and a backslash is refused in each spelling in both files`() {
        // Codex a2-r1: each spelling Credentials.redact counts, appended to each file the import reads.
        val key = "synthetic-only:${QUOTE}${BS}sample"
        val spellings = listOf(key, escaped(key), escaped(escaped(key)))
        for (file in listOf(LiveLogSource.MANIFEST, ReplayFiles.SESSION)) {
            for ((depth, form) in spellings.withIndex()) {
                val dir = pulledFixture(temp, observeTap)
                val path = dir.resolve(file)
                path.writeText(path.readText() + "\n" + form)
                val refused = refusal(dir, listOf(key))
                assertTrue(
                    "keys of the run are in $file: {{credential:1}} 1 time(s)" in refused,
                    "$file $depth: $refused",
                )
                assertEquals(emptyList<String>(), spellings.filter { it in refused }, "$file $depth")
            }
        }
    }

    private fun gitleaks(): Path {
        val script = temp.resolve("gitleaks")
        if (!script.exists()) {
            script.writeText("#!/bin/sh\nexit 0\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    @Test
    fun `a key that reaches the staged fixture past the import is not installed`() {
        // The source's description goes into scenario.json and nowhere the normalizer reads.
        val quoted = "synthetic-only:${QUOTE}${BS}sample"
        val cells = mapOf("as written" to (KEY to KEY), "escaped once" to (quoted to escaped(quoted)))
        for ((cell, spelled) in cells) {
            val (key, inFile) = spelled
            val loaded =
                LiveLogSource.load(
                    pulledFixture(temp, observeTap),
                    NAME,
                    listOf(key),
                    SAME_BUILD,
                    unclassified = emptyList(),
                )
            val source =
                object : RecordingSource by loaded {
                    override val description: String = "run with $key"
                }
            val work = temp.resolve("work-${cell.replace(' ', '-')}")
            val dir = temp.resolve("sessions-${cell.replace(' ', '-')}").resolve(NAME)
            val failure =
                assertThrows<IllegalStateException> {
                    runTest { SessionRecorder.record(this, source, dir, work, gitleaks()) }
                }
            val staged =
                work
                    .resolve(NAME)
                    .resolve(SessionRecorder.STAGED)
                    .resolve(ReplayFiles.SCENARIO)
                    .readText()
            assertTrue(inFile in staged, "$cell: the staged scenario.json holds the key")
            val message = failure.message.orEmpty()
            val want =
                "${SessionRecorder.NOT_RECORDED}: keys of the run are in the staged fixture: " +
                    "${ReplayFiles.SCENARIO}: {{credential:1}} 1 time(s); find out how they got there"
            assertEquals(want, message, cell)
            assertFalse(dir.exists(), "$cell: nothing is installed")
        }
    }

    @Test
    fun `a key equal to a value the recording makes is refused by the recorder`() {
        // Codex a2-r1 S3: the phone's session has its own id, and the key is the id the run on the
        // JVM gives its session. The import finds no key; the recording has it, and is not
        // installed. The recorder's key check is no second copy of the import's.
        val key = ReplayHarness.SESSION.value
        val dir = pulledFixture(temp, observeTap, session = { it.replace(key, "synthetic-source-session") })
        val source = LiveLogSource.load(dir, NAME, listOf(key), SAME_BUILD, unclassified = emptyList())
        val target = temp.resolve("sessions").resolve(NAME)
        val failure =
            assertThrows<IllegalStateException> {
                runTest { SessionRecorder.record(this, source, target, temp.resolve("work"), gitleaks()) }
            }
        val want =
            "${SessionRecorder.NOT_RECORDED}: keys of the run are in the recording: {{credential:1}} 3 time(s); " +
                "find out how they got into the phone's log"
        assertEquals(want, failure.message)
        assertFalse(target.exists(), "nothing is installed")
    }

    private companion object {
        const val NAME = "web-cart"
        const val KEY = "not-a-real-key"
        val KEYS = listOf(KEY)

        /** A backslash, so that an escape is spelled out in the test data and not in this file. */
        const val BS = "\\"
        const val QUOTE = "\""

        /** Where a cell puts the key, spelled as [SPELLED] in the file. */
        const val MARK = "KEY-PLACEHOLDER"

        /** The key with its first letter as a JSON escape, which decodes to the key. */
        val SPELLED = "${BS}u006e" + KEY.drop(1)
    }
}
