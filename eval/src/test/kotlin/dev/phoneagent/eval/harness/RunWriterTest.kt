package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.RunScene
import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.metrics.HarnessError
import dev.phoneagent.eval.metrics.HarnessInvalid
import org.junit.jupiter.api.Assertions.assertArrayEquals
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

/** A live batch's run directory: what the judge reads, redacted, and nothing written twice or outside. */
class RunWriterTest {
    @TempDir
    lateinit var runs: Path

    private val redaction = Redaction(listOf(Secret(KEY)))

    @Test
    fun `the manifest, a run's record, snapshots and web events are written where the judge reads them`() {
        val writer = RunWriter.create(runs, RUN_ID, redaction)
        assertEquals(runs.resolve(RUN_ID), writer.root)
        writer.manifest(MANIFEST_SAMPLE)
        val dir = writer.runDir("read-android-version", RunMode.A, 2)
        assertEquals(writer.root.resolve("read-android-version/a-2"), dir)
        val record = record(RunMode.A, wallMs = 9_000)
        writer.record(dir, record)
        val snapshot = DeviceSnapshot(properties = mapOf(RELEASE to "16"))
        writer.snapshot(dir, DEVICE_BEFORE, snapshot)
        val events = listOf(WebEvent(1, "/cart/pay", mapOf("item" to "毛巾")))
        writer.webEvents(dir, events)
        assertEquals(MANIFEST_SAMPLE, RunJson.manifestOf(dir, writer.root.resolve(MANIFEST).readText()))
        assertEquals(record, RunJson.runRecordOf(dir, dir.resolve(RUN_RECORD).readText()))
        assertEquals(snapshot, EvidenceJson.snapshotOf(dir, dir.resolve(DEVICE_BEFORE).readText()))
        assertEquals(events, EvidenceJson.webEventsOf(dir, dir.resolve(WEB_EVENTS).readText()))
    }

    @Test
    fun `a secret in a text becomes its placeholder, and a file that is not text with one is not written`() {
        val writer = RunWriter.create(runs, RUN_ID, redaction)
        val dir = writer.runDir("t", RunMode.B, 1)
        writer.record(dir, record(harnessInvalid = HarnessInvalid(HarnessError.DEVICE_LOST, "adb said $KEY")))
        val written = dir.resolve(RUN_RECORD).readText()
        assertFalse(KEY in written, written)
        assertTrue("adb said {{secret:1}}" in written, written)
        writer.session(
            dir,
            PHONE_SESSION,
            mapOf(
                "session.jsonl" to "{\"k\":\"$KEY\"}\n".toByteArray(),
                "blobs/a.png" to byteArrayOf(9),
            ),
        )
        assertEquals("{\"k\":\"{{secret:1}}\"}\n", dir.resolve("$PHONE_SESSION/session.jsonl").readText())
        writer.audit(dir, "{\"call\":\"$KEY\"}\n".toByteArray())
        assertEquals("{\"call\":\"{{secret:1}}\"}\n", dir.resolve(MCP_AUDIT).readText())
        assertArrayEquals(byteArrayOf(9), Files.readAllBytes(dir.resolve("$PHONE_SESSION/blobs/a.png")))
        val other = writer.runDir("t", RunMode.B, 2)
        val leak =
            assertThrows<HarnessException> {
                writer.session(
                    other,
                    PHONE_SESSION,
                    mapOf("blobs/b.bin" to byteArrayOf(0) + KEY.toByteArray()),
                )
            }
        assertEquals("b.bin holds a secret; nothing written", leak.message)
        assertFalse(other.resolve("$PHONE_SESSION/blobs/b.bin").exists())
    }

    @Test
    fun `a run's scene is written redacted, and only its files are dropped`() {
        val writer = RunWriter.create(runs, RUN_ID, redaction)
        val dir = writer.runDir("t", RunMode.A, 1)
        writer.record(dir, record(RunMode.A))
        writer.scene(dir, RunScene("app said $KEY\n", byteArrayOf(1, 2)))
        assertEquals("app said {{secret:1}}\n", dir.resolve(LOGCAT).readText())
        assertArrayEquals(byteArrayOf(1, 2), Files.readAllBytes(dir.resolve(FINAL_SCREEN)))
        writer.dropScene("t", RunMode.A, 1)
        assertEquals(listOf(RUN_RECORD), Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList() })
        writer.dropScene("t", RunMode.A, 1)
        val real = writer.runDir("t", RunMode.A, 2)
        writer.scene(real, RunScene("", null))
        assertEquals("", real.resolve(LOGCAT).readText())
        assertFalse(real.resolve(FINAL_SCREEN).exists())
        val leak = writer.runDir("t", RunMode.A, 3)
        assertThrows<HarnessException> { writer.scene(leak, RunScene("", KEY.toByteArray())) }
        assertFalse(leak.resolve(FINAL_SCREEN).exists())
    }

    @Test
    fun `a scene whose log lines tell of a pairing code, as written, is deleted and stops the batch`() {
        val writer = RunWriter.create(runs, RUN_ID, redaction)
        val dir = writer.runDir("t", RunMode.A, 1)
        val scene = RunScene("updateUIPairCode: 482913\n", byteArrayOf(1, 2))
        val told = assertThrows<HarnessException> { writer.scene(dir, scene) }
        assertEquals("$LOGCAT in $dir tells of a pairing code; deleted", told.message)
        assertFalse(dir.resolve(LOGCAT).exists())
        assertFalse(dir.resolve(FINAL_SCREEN).exists())
    }

    @Test
    fun `the harness log is appended to, redacted, and refuses a credential's shape`() {
        val writer = RunWriter.create(runs, RUN_ID, redaction)
        writer.log("adb shell content write (${KEY.length} chars)")
        writer.log("key $KEY")
        assertEquals(
            "adb shell content write (17 chars)\nkey {{secret:1}}\n",
            writer.root.resolve(HARNESS_LOG).readText(),
        )
        assertThrows<HarnessException> { writer.log("Authorization: " + "Bear" + "er abcdefgh.1234") }
    }

    @Test
    fun `nothing is written twice, outside a session directory, or into a run id that is taken or malformed`() {
        val writer = RunWriter.create(runs, RUN_ID, redaction)
        writer.manifest(MANIFEST_SAMPLE)
        assertThrows<HarnessException> { writer.manifest(MANIFEST_SAMPLE) }
        val first = writer.runDir("t", RunMode.A, 1)
        writer.audit(first, byteArrayOf())
        assertThrows<HarnessException> { writer.audit(first, byteArrayOf()) }
        val dir = writer.runDir("t", RunMode.B, 1)
        assertThrows<HarnessException> { writer.runDir("t", RunMode.B, 1) }
        assertThrows<HarnessException> { writer.session(dir, PHONE_SESSION, mapOf("../escape.jsonl" to byteArrayOf())) }
        assertFalse(dir.resolve("escape.jsonl").exists())
        assertThrows<HarnessException> { RunWriter.create(runs, RUN_ID, redaction) }
        assertThrows<IllegalArgumentException> { RunWriter.create(runs, "../$RUN_ID", redaction) }
    }

    @Test
    fun `a run directory is made in a runs directory that is a link, open to its owner only`() {
        val disk = Files.createDirectory(runs.resolve("disk"))
        val linked = Files.createSymbolicLink(runs.resolve("linked"), disk)
        val writer = RunWriter.create(linked, RUN_ID, redaction)
        assertTrue(Files.isDirectory(disk.resolve(RUN_ID)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(writer.root)))
    }

    private companion object {
        const val KEY = "test-key-not-real"
        const val RUN_ID = "20261122T010203Z-a1b2c3"
    }
}
