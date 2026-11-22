package dev.phoneagent.core.replay

import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.InboxEntry
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * What the live import says when it refuses, reading and recording alike: a fixed reason, a
 * place the import's own code found and counts, and nothing else. Each input holds a synthetic
 * marker of its own, none of them the key: the import directory, the fixture's name, the target
 * directory, the work directory the fixture is staged in, a call id of the log (spelled as a
 * seq), a blob's name and the user's text. Neither the message nor any cause in its chain may
 * hold one, nor the key; nothing is installed, and nothing reaches stderr but a fixed warning.
 */
@Timeout(120)
class LiveLogRefusalsTest {
    @TempDir
    lateinit var temp: Path

    private val observeTap: Path = SnapshotMode.fixtures.resolve("observe-tap")

    /** A fixture with frames: one blob, referenced first by the `screen/frame` at seq 19. */
    private val pruned: Path = SnapshotMode.fixtures.resolve("prune-responses")

    /** What [block] threw, as its class, message and every cause's; `"nothing thrown"` when it did not. */
    @Suppress("TooGenericExceptionCaught") // The cell checks whatever comes out, an Error included.
    private fun thrown(block: () -> Unit): String =
        try {
            block()
            "nothing thrown"
        } catch (failure: Throwable) {
            // What the cell checks.
            generateSequence(failure) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
        }

    /** A cell: what it must say, and how it fails ([got], run once). */
    private class Cell(
        val want: String,
        run: () -> String,
    ) {
        val got: String by lazy(run)
    }

    /** Fails unless no cell's failure holds a marker or the key, and each is what it wants. */
    private fun assertSaid(cells: Map<String, Cell>) {
        val leaked = cells.mapValues { (_, cell) -> MARKERS.filter { it in cell.got } }.filterValues { it.isNotEmpty() }
        assertEquals(emptyMap<String, List<String>>(), leaked, "markers in a failure, its causes or stderr")
        assertEquals(cells.mapValues { it.value.want }, cells.mapValues { it.value.got })
    }

    /** A new directory under [temp] whose name holds [marker]. */
    private fun marked(marker: String): Path = Files.createTempDirectory(temp, "$marker-")

    private fun pulled(
        fixture: Path = observeTap,
        session: (String) -> String = { it },
    ): Path = pulledFixture(marked(IMPORT), fixture, session = session)

    private fun load(dir: Path): LiveLogSource =
        LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList())

    private fun blob(dir: Path): Path = Files.list(dir.resolve(ReplayFiles.BLOBS)).use { it.toList() }.single()

    private fun unreadable(file: Path) {
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"))
        assumeFalse(Files.isReadable(file), "this user reads files it may not (root)")
    }

    /** The log of prune-responses pulled into [dir], its blob named [name] and holding [bytes]. */
    private fun renamedBlob(
        dir: Path,
        name: String,
        bytes: ByteArray,
    ): Path {
        val session = dir.resolve(ReplayFiles.SESSION)
        session.writeText(session.readText().replace(blob(dir).name, name))
        val named = dir.resolve(ReplayFiles.BLOBS).resolve(name)
        Files.move(blob(dir), named)
        named.writeBytes(bytes)
        return named
    }

    /** observe-tap's log with one more `inbox/spliced` at its end that adds two follow-ups of [text]. */
    private fun twoInputs(text: String): String {
        val log = SessionCodec().read(text.toByteArray())
        val inputs = List(2) { InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text("$TEXT $it"))) }
        val splice = InboxSpliced(InboxQueue.NEXT_TURN, removed = 0, added = inputs)
        return FixtureTexts.canonical(log.copy(records = log.records + SessionRecord(log.lastSeq + 1, 0, splice)))
    }

    @Test
    fun `a refusal of the import names no input, no directory and no name`() {
        val notTheirName = "blobs/ holds entries whose content does not match their name: 1"
        val cells =
            mapOf(
                "live.json missing" to
                    Cell(notImported("live.json is missing")) {
                        thrown { load(pulled().also { it.resolve(LiveLogSource.MANIFEST).deleteExisting() }) }
                    },
                "live.json unreadable" to
                    Cell(notImported("live.json cannot be read")) {
                        thrown { load(pulled().also { unreadable(it.resolve(LiveLogSource.MANIFEST)) }) }
                    },
                "session.jsonl unreadable" to
                    Cell(notImported("session.jsonl cannot be read")) {
                        thrown { load(pulled().also { unreadable(it.resolve(ReplayFiles.SESSION)) }) }
                    },
                // The IOException's message is the blob's path, which holds its name.
                "a blob named by a marker, unreadable" to
                    Cell(notImported("blobs/ entry 1 cannot be read")) {
                        val dir = pulled(pruned)
                        unreadable(renamedBlob(dir, MARK_NAMED, MARK_BYTES))
                        thrown { load(dir) }
                    },
                "a stray blob named by a marker" to
                    Cell(notImported("$notTheirName; blobs/ holds entries the log does not reference: 1")) {
                        thrown {
                            load(pulled(pruned).also { it.resolve(ReplayFiles.BLOBS).resolve(MARK_HEX).writeText("x") })
                        }
                    },
                "a referenced blob whose content is not its name" to
                    Cell(notImported(notTheirName)) {
                        thrown { load(pulled(pruned).also { blob(it).writeBytes(pulledFrame(TEXT.toByteArray())) }) }
                    },
                "a referenced blob that is missing, another named by a marker" to
                    Cell(
                        notImported(
                            "the log references blobs that blobs/ does not hold: 1, the first at seq 19; " +
                                "blobs/ holds entries the log does not reference: 1",
                        ),
                    ) {
                        val dir = pulled(pruned)
                        val session = dir.resolve(ReplayFiles.SESSION)
                        renamedBlob(dir, MARK_NAMED, MARK_BYTES)
                        session.writeText(session.readText().replace(MARK_NAMED, MARK_HEX))
                        thrown { load(dir) }
                    },
                "a blob nothing references, named by a marker" to
                    Cell(notImported("blobs/ holds entries the log does not reference: 1")) {
                        val dir = pulled(pruned)
                        dir.resolve(ReplayFiles.BLOBS).resolve(MARK_NAMED).writeBytes(MARK_BYTES)
                        thrown { load(dir) }
                    },
                "the user side, which quotes the user's text" to
                    Cell(notImported("the user side (UserScript) cannot be given again: IllegalArgumentException")) {
                        thrown { load(pulled(session = ::twoInputs)) }
                    },
            )
        assertSaid(cells)
    }

    private fun gitleaks(
        exit: Int = 0,
        output: String = "",
    ): Path {
        val script = Files.createTempFile(temp, "gitleaks-", "")
        script.writeText("#!/bin/sh\nprintf '%s\\n' '$output'\nexit $exit\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return script
    }

    /**
     * What recording [source] into a target directory and a work directory that hold their markers
     * throws, with [gitleaks] (`null`: not installed), then what reached stderr, then whether the
     * fixture was installed. [work] makes the work directory, given the one under [temp].
     */
    private fun recorded(
        source: RecordingSource,
        gitleaks: Path? = gitleaks(),
        work: (Path) -> Path = { it },
    ): String {
        val target = marked(TARGET).resolve(NAME)
        val workDir = marked(WORK)
        val err = ByteArrayOutputStream()
        val before = System.err
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val failure =
            try {
                thrown { runTest { SessionRecorder.record(this, source, target, work(workDir), gitleaks) } }
            } finally {
                System.setErr(before)
                Files.setPosixFilePermissions(workDir, PosixFilePermissions.fromString("rwx------"))
            }
        val stderr = err.toString(Charsets.UTF_8).trim()
        val said = if (stderr.isEmpty()) "" else " | stderr: $stderr"
        return failure + said + if (target.exists()) " (installed)" else ""
    }

    /** observe-tap's last seq. */
    private val count: Long =
        SessionCodec()
            .read(Tokens.materializeSession(observeTap.resolve(ReplayFiles.SESSION).readText()).toByteArray())
            .lastSeq

    /** The log [text] with a runtime context after its end, then a follow-up the replay never reaches. */
    private fun late(text: String): String {
        val log = SessionCodec().read(text.toByteArray())
        val context = UserMessage(UserMessageKind.RUNTIME_CONTEXT, listOf(Part.Text("synthetic context")))
        val input =
            InboxSpliced(
                InboxQueue.NEXT_TURN,
                removed = 0,
                added = listOf(InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text(TEXT)))),
            )
        val tail = listOf(SessionRecord(count + 1, 0, context), SessionRecord(count + 2, 0, input))
        return FixtureTexts.canonical(log.copy(records = log.records + tail))
    }

    /**
     * The log [text] with the tap's call id spelled as a seq far past the log's end, and the device
     * given another target than replay gives: what escapes the loop quotes the call.
     */
    private fun elsewhere(text: String): String {
        val tapped = "\"action\":{\"type\":\"tap\",\"target\":{\"type\":\"ref\",\"ref\":\"e"
        check(text.split(tapped).size == 2) { "one tap" }
        return text.replace("\"call-2\"", "\"$CALL\"").replace("${tapped}3\"", "${tapped}4\"")
    }

    /** [source] with a model that fails with an exception quoting the input. */
    private fun failing(source: RecordingSource): RecordingSource =
        object : RecordingSource by source {
            override fun model(): ChatModel = throw IOException("$TEXT in $NAME", IOException(TARGET))
        }

    @Test
    fun `a refusal of the run names no input, no directory and no name`() {
        val cells =
            mapOf(
                "a stimulus that never comes due" to
                    Cell(
                        notRecorded(
                            "AssertionError",
                            "stimulus 2 of 2 (input followup), given after seq ${count + 1}: it never came due " +
                                "within ${SessionDriver.HORIZON_MS} ms of virtual time; " +
                                "the replayed log is at seq $count",
                        ),
                    ) { recorded(load(pulled(session = ::late))) },
                "a run that fails on the device side, the call id spelled as a seq" to
                    Cell(notRecorded("AssertionError", "the run failed: AssertionError escaped the loop")) {
                        recorded(load(pulled(session = ::elsewhere)))
                    },
                "the model fails with an exception that quotes the input" to
                    Cell(notRecorded("IllegalStateException", "the recording failed: IOException")) {
                        recorded(failing(load(pulled())))
                    },
                "the staged fixture cannot be written" to
                    Cell(notRecorded("IllegalStateException", "the recording failed: AccessDeniedException")) {
                        recorded(load(pulled())) { work ->
                            Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("r-x------"))
                            assumeFalse(Files.isWritable(work), "this user writes where it may not (root)")
                            work
                        }
                    },
            )
        assertSaid(cells)
    }

    @Test
    fun `a refusal of the checks names no input, no directory, no name and no tool's output`() {
        val cells =
            mapOf(
                "gitleaks finds something" to
                    Cell(
                        notRecorded(
                            "IllegalStateException",
                            "gitleaks found something in the staged fixture (findings: 1); scan it again to see it " +
                                "(its report quotes the fixture)",
                        ),
                    ) { recorded(load(pulled()), gitleaks(Gitleaks.LEAKS_EXIT, "RuleID: $TEXT")) },
                "gitleaks fails" to
                    Cell(
                        notRecorded(
                            "IllegalStateException",
                            "gitleaks failed or did not finish: the staged fixture is not scanned",
                        ),
                    ) { recorded(load(pulled()), gitleaks(3, TEXT)) },
                "gitleaks is not installed" to
                    Cell(
                        notRecorded(
                            "IllegalStateException",
                            "gitleaks is not installed; a live recording with 1 key(s) is installed only after a scan",
                        ) + " | stderr: gitleaks not installed: the staged fixture is not scanned",
                    ) { recorded(load(pulled()), gitleaks = null) },
                "a session that differs" to
                    Cell(
                        notRecorded(
                            "IllegalStateException",
                            "run again on the JVM, the session is not the one the phone logged (another build on the " +
                                "phone, or a device fact the log does not hold): first difference: record seq 26 " +
                                "(tool/result), a value",
                        ),
                    ) { recorded(load(pulled { it.replace("已点击 @e3。", "已点击 @e3。$TEXT") })) },
            )
        assertSaid(cells)
    }

    @Test
    fun `a live import's test is named by its category and number, and its replay's failure by its class`() {
        val tests = SessionReplayTest().recording(LiveImport(marked(IMPORT), NAME)).map { it.displayName }
        assertEquals(listOf("live import 1"), tests)
        val installed = "${LiveDiagnostics.INSTALLED}: "
        val cells =
            mapOf(
                "an assertion" to
                    Cell("AssertionError: ${installed}AssertionError") {
                        thrown {
                            val failed = AssertionError("$NAME: $TEXT", IOException(TARGET))
                            LiveDiagnostics.installedReplay { throw failed }
                        }
                    },
                "an exception" to
                    Cell("AssertionError: ${installed}IOException") {
                        thrown {
                            LiveDiagnostics.installedReplay { throw IOException("$TARGET/$NAME", IOException(TEXT)) }
                        }
                    },
                "nothing" to Cell("nothing thrown") { thrown { LiveDiagnostics.installedReplay {} } },
            )
        assertSaid(cells)
    }

    private companion object {
        const val KEY = "not-a-real-key"
        val KEYS = listOf(KEY)

        /** The markers, one per input: none is the key or holds it. */
        const val IMPORT = "synthetic-import-dir-mq"
        const val NAME = "synthetic-fixture-name-mq"
        const val TARGET = "synthetic-target-dir-mq"
        const val WORK = "synthetic-work-dir-mq"
        const val TEXT = "synthetic-user-text-mq"

        /** A call id spelled as a seq past any log's end, and the number that marks it. */
        const val CALL = "seq 97133427"
        const val CALL_MARK = "97133427"

        /** A blob's name the log can reference, as a marker. */
        val MARK_HEX = "decaf".repeat(12) + "1234"

        /** Bytes, and the blob name they have. */
        val MARK_BYTES = "synthetic-blob-mq".toByteArray()
        val MARK_NAMED = ReplayFiles.sha256(MARK_BYTES)

        val MARKERS = listOf(IMPORT, NAME, TARGET, WORK, TEXT, CALL_MARK, MARK_HEX, MARK_NAMED, KEY)

        fun notImported(reason: String): String = "IllegalArgumentException: ${LiveLogSource.NOT_IMPORTED}: $reason"

        fun notRecorded(
            type: String,
            reason: String,
        ): String = "$type: ${SessionRecorder.NOT_RECORDED}: $reason"
    }
}
