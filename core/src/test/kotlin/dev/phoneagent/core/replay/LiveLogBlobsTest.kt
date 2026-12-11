package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotAnalyzer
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
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * The blobs of a live import. A key is looked for in their bytes too, in the
 * spellings it is looked for in `live.json` and the log, and named by the blob's number, never its
 * name or content; each blob must be the image the log says it is (its mime type, by the first
 * bytes), so that the privacy checklist's review of the frames, which looks at images, sees all of
 * it. The recorder scans the staged `blobs/` as well.
 */
class LiveLogBlobsTest {
    @TempDir
    lateinit var temp: Path

    /** A fixture with frames: one blob, referenced first by the `screen/frame` at seq 19. */
    private val pruned: Path = SnapshotMode.fixtures.resolve("prune-responses")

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

    /**
     * prune-responses pulled, its one blob replaced by [bytes] (the log naming it by its new hash),
     * declared as [mime] wherever the log gives the blob's mime type.
     */
    private fun withBlob(
        bytes: ByteArray,
        mime: String = PNG,
    ): Path {
        val dir = pulledFixture(temp, pruned)
        val blobs = dir.resolve(ReplayFiles.BLOBS)
        val old = Files.list(blobs).use { it.toList() }.single()
        val name = ReplayFiles.sha256(bytes)
        Files.delete(old)
        blobs.resolve(name).writeBytes(bytes)
        val session = dir.resolve(ReplayFiles.SESSION)
        session.writeText(
            session
                .readText()
                .replace(old.fileName.toString(), name)
                .replace("\"mime\":\"$PNG\"", "\"mime\":\"$mime\""),
        )
        return dir
    }

    /** A legal PNG (what a pulled fixture's frame is) with [tail] after its end. */
    private fun png(tail: ByteArray = byteArrayOf()): ByteArray = pulledFrame(byteArrayOf(1)) + tail

    /** [value] as it appears inside a JSON string, without the quotes. */
    private fun escaped(value: String): String = JsonPrimitive(value).toString().drop(1).dropLast(1)

    @Test
    fun `a pulled frame is a legal image, and loads`() {
        val frame = pulledFrame(byteArrayOf(0x50, 0x41))
        assertEquals(PNG_MAGIC.toList(), frame.take(PNG_MAGIC.size))
        assertEquals("loaded", refusal(pulledFixture(temp, pruned)))
        assertEquals("loaded", refusal(withBlob(png())))
    }

    @Test
    fun `a blob of a key's plain text is refused, by its number`() {
        // A frame replaced by a file holding only the key, in no other file.
        val refused = refusal(withBlob(KEY.toByteArray()))
        assertTrue("keys of the run are in blobs/ entry 1: {{credential:1}} 1 time(s)" in refused, refused)
        assertFalse(KEY in refused, refused)
    }

    @Test
    fun `a key in an image is refused in each spelling the other files are scanned for`() {
        val key = "synthetic-only:${QUOTE}${BS}sample"
        val spellings = listOf(key, escaped(key), escaped(escaped(key)))
        val got =
            spellings.indices.associateWith { depth ->
                val image = png("tEXt ${spellings[depth]} end".toByteArray())
                val refused = refusal(withBlob(image), secrets = listOf(key))
                val named = ReplayFiles.sha256(image) in refused || spellings.any { it in refused }
                "keys of the run are in blobs/ entry 1: {{credential:1}} 1 time(s)" in refused && !named
            }
        assertEquals(spellings.indices.associateWith { true }, got)
    }

    @Test
    fun `a blob that is not the image its mime type says is refused, by the seq that references it`() {
        val notImage = "blobs that are not the image the log says they are: 1, the first referenced at seq 19"
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0x10)
        val webp = "RIFF".toByteArray() + byteArrayOf(4, 0, 0, 0) + "WEBPVP8L".toByteArray()
        val cells =
            mapOf(
                "a PNG as image/png" to (withBlob(png()) to "loaded"),
                "a JPEG as image/jpeg" to (withBlob(jpeg, "image/jpeg") to "loaded"),
                "a WebP as image/webp" to (withBlob(webp, "image/webp") to "loaded"),
                "text as image/png" to (withBlob("synthetic frame text".toByteArray()) to notImage),
                "a JPEG as image/png" to (withBlob(jpeg) to notImage),
                "a PNG as image/webp" to (withBlob(png(), "image/webp") to notImage),
                "a RIFF that is no WebP as image/webp" to
                    (
                        withBlob("RIFF".toByteArray() + byteArrayOf(4, 0, 0, 0) + "WAVE".toByteArray(), "image/webp") to
                            notImage
                    ),
                "the PNG signature cut short" to (withBlob(PNG_MAGIC.copyOf(7)) to notImage),
                "nothing as image/jpeg" to (withBlob(byteArrayOf(), "image/jpeg") to notImage),
            )
        val got =
            cells.mapValues { (_, cell) ->
                refusal(cell.first).removePrefix("${LiveLogSource.NOT_IMPORTED}: ")
            }
        assertEquals(cells.mapValues { it.value.second }, got)
    }

    @Test
    fun `an object that references a blob with no mime type as a string is refused, by its seq`() {
        val notImage = "blobs that are not the image the log says they are: 1, the first referenced at seq 21"
        val cells =
            mapOf(
                "a mime type as a string" to (",\"mime\":\"$PNG\"" to "loaded"),
                "no mime type" to ("" to notImage),
                "a mime type that is a number" to (",\"mime\":1" to notImage),
            )
        val got =
            cells.mapValues { (_, cell) ->
                // The tool/result at seq 21, after the frame at seq 19 that names the blob with its mime type.
                val dir = pulledFixture(temp, pruned)
                val blob =
                    Files
                        .list(dir.resolve(ReplayFiles.BLOBS))
                        .use { it.toList() }
                        .single()
                        .fileName
                val session = dir.resolve(ReplayFiles.SESSION)
                val text = session.readText()
                val details = "\"details\":{\"screen\":\"s33\""
                check(text.split(details).size == 2) { "one object to add the reference to" }
                session.writeText(text.replace(details, details.replace("{", "{\"blob\":\"$blob\"${cell.first},")))
                refusal(dir).removePrefix("${LiveLogSource.NOT_IMPORTED}: ")
            }
        assertEquals(cells.mapValues { it.value.second }, got)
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
    fun `a key in a frame that reaches the staged fixture past the import is not installed`() {
        val loaded = LiveLogSource.load(pulledFixture(temp, pruned), NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        val keyed = png(KEY.toByteArray())
        val source =
            object : RecordingSource by loaded {
                override fun screen(
                    analyzer: SnapshotAnalyzer,
                    currentCall: suspend () -> ToolCallId?,
                ): ScreenPort {
                    val port = loaded.screen(analyzer, currentCall)
                    return object : ScreenPort by port {
                        override suspend fun frame(
                            maxEdge: Int,
                            som: Boolean,
                        ): Frame? = port.frame(maxEdge, som)?.let { Frame(keyed, it.mime, it.width, it.height, it.som) }
                    }
                }
            }
        val dir = temp.resolve("sessions").resolve(NAME)
        val failure =
            assertThrows<IllegalStateException> {
                runTest { SessionRecorder.record(this, source, dir, temp.resolve("work"), gitleaks()) }
            }
        val want =
            "${SessionRecorder.NOT_RECORDED}: keys of the run are in the staged fixture: " +
                "blobs/ entry 1: {{credential:1}} 1 time(s); find out how they got there"
        assertEquals(want, failure.message)
        assertFalse(dir.exists(), "nothing is installed")
    }

    private companion object {
        const val NAME = "web-cart"
        const val KEY = "not-a-real-key"
        val KEYS = listOf(KEY)
        const val PNG = "image/png"
        val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        /** A backslash, so that an escape is spelled out in the test data and not in this file. */
        const val BS = "\\"
        const val QUOTE = "\""
    }
}
