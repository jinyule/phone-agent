package dev.phoneagent.core.replay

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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * What the live import says when it refuses past the parsers, reading and
 * recording alike: a blob by count or the seq that references it, a file that cannot be read by
 * its place, a stimulus by its kind, number and the seq it waits for, gitleaks by its count; never
 * a name, an input or another tool's output, and never a key, the import's name and directories
 * included, whose keys are redacted once the whole message is put together. Each cell puts a
 * synthetic marker where the refusal is; neither the marker nor the key may be in the message or
 * in a cause. A refusal of a recording names no cause at all.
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

    /**
     * The cells whose failure lacks what they want, starts otherwise than [start] (its class and
     * the redacted name), or holds a marker or the key.
     */
    private fun missed(
        cells: Map<String, Cell>,
        start: String,
    ): Map<String, String> =
        cells
            .mapValues { (_, cell) -> cell.want to cell.got }
            .filterValues { (want, got) ->
                want !in got || !got.startsWith(start) || listOf(MARK, MARK_HEX, MARK_NAMED, KEY).any { it in got }
            }.mapValues { it.value.second }

    /** A directory under [temp] whose name holds the key, as an import's or a target's can. */
    private fun keyed(prefix: String): Path = Files.createTempDirectory(temp, "$prefix-$KEY-")

    private fun pulled(
        fixture: Path = observeTap,
        session: (String) -> String = { it },
    ): Path = pulledFixture(keyed("pulled"), fixture, session = session)

    private fun load(dir: Path): LiveLogSource =
        LiveLogSource.load(dir, KEY, KEYS, SAME_BUILD, unclassified = emptyList())

    private fun blob(dir: Path): Path = Files.list(dir.resolve(ReplayFiles.BLOBS)).use { it.toList() }.single()

    @Test
    fun `a refusal of the blobs counts them and names the seq that references one, never a name`() {
        val notTheirName = "blobs/ holds entries whose content does not match their name: 1"
        val cells =
            mapOf(
                // A blob named by the marker, whose content does not match it.
                "a stray blob whose content is not its name" to
                    Cell(notTheirName) {
                        thrown {
                            load(
                                pulled(pruned).also { it.resolve(ReplayFiles.BLOBS).resolve(MARK_HEX).writeText("x") },
                            )
                        }
                    },
                "a referenced blob whose content is not its name" to
                    Cell(notTheirName) {
                        thrown { load(pulled(pruned).also { blob(it).writeBytes(pulledFrame(MARK.toByteArray())) }) }
                    },
                "a referenced blob that is missing" to
                    Cell("the log references blobs that blobs/ does not hold: 1, the first at seq 19") {
                        val dir = pulled(pruned)
                        val name = blob(dir).name
                        val session = dir.resolve(ReplayFiles.SESSION)
                        session.writeText(session.readText().replace(name, MARK_HEX))
                        Files.move(blob(dir), dir.resolve(ReplayFiles.BLOBS).resolve(MARK_NAMED))
                        dir.resolve(ReplayFiles.BLOBS).resolve(MARK_NAMED).writeBytes(MARK_BYTES)
                        thrown { load(dir) }
                    },
                "a blob nothing references" to
                    Cell("blobs/ holds entries the log does not reference: 1") {
                        thrown {
                            load(
                                pulled(
                                    pruned,
                                ).also { it.resolve(ReplayFiles.BLOBS).resolve(MARK_NAMED).writeBytes(MARK_BYTES) },
                            )
                        }
                    },
            )
        assertEquals(emptyMap<String, String>(), missed(cells, NOT_IMPORTED))
    }

    private fun unreadable(file: Path) {
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"))
        assumeFalse(Files.isReadable(file), "this user reads files it may not (root)")
    }

    @Test
    fun `a file of the import that cannot be read is refused by its place, and the key in its directory redacted`() {
        val cells =
            mapOf(
                "live.json" to
                    Cell("live.json cannot be read") {
                        thrown { load(pulled().also { unreadable(it.resolve(LiveLogSource.MANIFEST)) }) }
                    },
                "session.jsonl" to
                    Cell("session.jsonl cannot be read") {
                        thrown { load(pulled().also { unreadable(it.resolve(ReplayFiles.SESSION)) }) }
                    },
                // The blob is named by the marker: its path, the IOException's message, holds it.
                "a blob" to
                    Cell("blobs/ entry 1 cannot be read") {
                        val dir = pulled(pruned)
                        val session = dir.resolve(ReplayFiles.SESSION)
                        session.writeText(session.readText().replace(blob(dir).name, MARK_NAMED))
                        val named = dir.resolve(ReplayFiles.BLOBS).resolve(MARK_NAMED)
                        Files.move(blob(dir), named)
                        named.writeBytes(MARK_BYTES)
                        unreadable(named)
                        thrown { load(dir) }
                    },
            )
        assertEquals(emptyMap<String, String>(), missed(cells, NOT_IMPORTED))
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

    /** What recording [source] into a target whose path holds the key throws, with [gitleaks]. */
    private fun recorded(
        source: RecordingSource,
        gitleaks: Path = gitleaks(),
    ): String {
        val target = keyed("sessions").resolve(KEY)
        val failure = thrown { runTest { SessionRecorder.record(this, source, target, keyed("work"), gitleaks) } }
        return failure + if (target.exists()) " (installed)" else ""
    }

    @Test
    fun `a refusal of the recording names where and why, and nothing of the input or the tools`() {
        val count =
            SessionCodec()
                .read(
                    Tokens.materializeSession(observeTap.resolve(ReplayFiles.SESSION).readText()).toByteArray(),
                ).records.size
                .toLong()
        val late = { text: String ->
            // A runtime context after the log's end, then a follow-up the replay never reaches.
            val log = SessionCodec().read(text.toByteArray())
            val context = UserMessage(UserMessageKind.RUNTIME_CONTEXT, listOf(Part.Text("synthetic context")))
            val input =
                InboxSpliced(
                    InboxQueue.NEXT_TURN,
                    removed = 0,
                    added = listOf(InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text(MARK)))),
                )
            val tail = listOf(SessionRecord(count + 1, 0, context), SessionRecord(count + 2, 0, input))
            FixtureTexts.canonical(log.copy(records = log.records + tail))
        }
        // The tap's call is named by the marker, and the device got another target than replay gives.
        val tapped = "\"action\":{\"type\":\"tap\",\"target\":{\"type\":\"ref\",\"ref\":\"e"
        val elsewhere = { text: String ->
            check(text.split(tapped).size == 2) { "one tap" }
            text.replace("\"call-2\"", "\"$MARK\"").replace("${tapped}3\"", "${tapped}4\"")
        }
        val failed =
            mapOf(
                "a stimulus that never comes due" to
                    Cell("stimulus 2 of 2 (input followup), given after seq ${count + 1}: it never came due") {
                        recorded(load(pulled(session = late)))
                    },
                "a run that fails on the device side" to
                    Cell(
                        "the run failed: AssertionError escaped the loop",
                    ) { recorded(load(pulled(session = elsewhere))) },
            )
        val refused =
            mapOf(
                "gitleaks finds something" to
                    Cell("gitleaks found something in the staged fixture (findings: 1)") {
                        recorded(load(pulled()), gitleaks(Gitleaks.LEAKS_EXIT, "RuleID: $MARK"))
                    },
                "gitleaks fails" to
                    Cell("gitleaks failed or did not finish") { recorded(load(pulled()), gitleaks(3, MARK)) },
                "a session that differs" to
                    Cell("run again on the JVM, the session is not the one the phone logged") {
                        recorded(load(pulled { it.replace("已点击 @e3。", "已点击 @e3。$MARK") }))
                    },
            )
        val got =
            missed(failed, "AssertionError: {{credential:1}}: ") +
                missed(refused, "IllegalStateException: {{credential:1}}: ")
        val caused = (failed + refused).filterValues { cell -> " <- " in cell.got || "(installed)" in cell.got }
        assertEquals(emptyMap<String, String>(), got + caused.mapValues { "has a cause, or was installed" })
    }

    private companion object {
        const val NOT_IMPORTED = "IllegalArgumentException: {{credential:1}}: not imported from "
        const val KEY = "not-a-real-key"
        val KEYS = listOf(KEY)

        /** Letters and hyphens. */
        const val MARK = "synthetic-marker-qz"

        /** A blob's name the log can reference, as a marker. */
        val MARK_HEX = "decaf".repeat(12) + "1234"

        /** Bytes, and the blob name they have. */
        val MARK_BYTES = MARK.toByteArray()
        val MARK_NAMED = ReplayFiles.sha256(MARK_BYTES)
    }
}
