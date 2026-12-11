package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.InboxEntry
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.ScreenFrame
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import kotlinx.coroutines.test.runTest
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
 * What a refusal of the live import says (WP11 design §7.2): where (a line and column, a seq, a
 * path of the manifest's own fields) and a fixed reason; never the input's text, its field names,
 * anything of a parser's or a script's message, the import's name or directory, or a key. Each
 * cell puts a synthetic marker where the refusal is; the marker must not come back.
 */
class LiveLogMessagesTest {
    @TempDir
    lateinit var temp: Path

    private val observeTap: Path = SnapshotMode.fixtures.resolve("observe-tap")

    private fun refusal(
        dir: Path,
        name: String = NAME,
        secrets: List<String> = KEYS,
    ): String =
        try {
            LiveLogSource.load(dir, name, secrets, SAME_BUILD, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the test checks.
            refused.message.orEmpty()
        }

    private fun pulled(
        manifest: (LiveManifest) -> LiveManifest = { it },
        manifestText: (String) -> String = { it },
        session: (String) -> String = { it },
    ): Path = pulledFixture(temp, observeTap, manifest, manifestText, session)

    /** The log [text] with the event at [seq] changed by [edit], written as this build writes it. */
    private fun edited(
        text: String,
        seq: Long,
        edit: (SessionEvent) -> SessionEvent,
    ): String {
        val log = SessionCodec().read(text.toByteArray())
        val records = log.records.map { if (it.seq == seq) it.copy(event = edit(it.event)) else it }
        return FixtureTexts.canonical(log.copy(records = records))
    }

    private fun record(
        seq: Long,
        type: String,
        data: String,
    ) = """{"seq":$seq,"time":0,"type":"$type","data":$data}"""

    /** A cell: the import directory [dir] makes, and the text its refusal must hold. */
    private class Cell(
        val want: String,
        val dir: () -> Path,
    )

    /** The cells of [cells] whose refusal lacks the text they want, or holds the marker. */
    private fun missed(cells: Map<String, Cell>): Map<String, String> =
        cells
            .mapValues { (_, cell) -> refusal(cell.dir()) }
            .filter { (cell, refused) -> cells.getValue(cell).want !in refused || MARK in refused }

    @Test
    fun `a refusal of the directory or live json names where and why, and nothing of the input`() {
        val description = Regex("\"description\": \"[^\"]*\"")
        val app = AppEntry("com.example.app", "x", true)
        val marked = { manifest: LiveManifest -> manifest.copy(description = MARK) }
        val cells =
            mapOf(
                "a stray entry" to
                    Cell("stray entries: 1 (an import directory holds") {
                        pulled().also { it.resolve("$MARK.txt").writeText("x") }
                    },
                "not JSON" to
                    Cell("live.json is not JSON") {
                        pulled(manifestText = { it.replace(description, "\"description\": \"run with $MARK\",") })
                    },
                "an unknown field" to
                    Cell("live.json: the top level: fields this build does not read: 1") {
                        pulled(manifestText = { it.replaceFirst("{", "{\"$MARK\": 1,") })
                    },
                "a value not of an enum" to
                    Cell("live.json: pool: not one of its values") {
                        pulled(manifestText = { it.replace("\"pool\": \"tuning\"", "\"pool\": \"$MARK\"") })
                    },
                "a string for a boolean" to
                    Cell("live.json: emulator: not true or false") {
                        pulled(manifestText = { it.replace("\"emulator\": true", "\"emulator\": \"$MARK\"") })
                    },
                "a missing field" to
                    Cell("live.json: mode: missing") {
                        pulled(manifest = marked, manifestText = { it.replace("    \"mode\": \"B\",\n", "") })
                    },
                "a map entry of another type" to
                    Cell("live.json: device.packages[entry 1]: not a string") {
                        pulled(manifestText = { it.replace("\"packages\": {}", "\"packages\": {\"$MARK\": 5}") })
                    },
                "a list item out of range" to
                    Cell("live.json: device.apps[0]: a value out of range") {
                        pulled(
                            manifest = { it.copy(device = it.device.copy(apps = listOf(app))) },
                            manifestText = { it.replace("\"com.example.app\"", "\"$MARK app\"") },
                        )
                    },
                "an object out of range" to
                    Cell("live.json: capabilities: a value out of range") {
                        val tokens = "\"contextTokens\": "
                        pulled(manifest = marked, manifestText = { it.replace("${tokens}128000", "${tokens}0") })
                    },
                "another format" to
                    Cell("live.json: format: not the format this build reads (1)") {
                        pulled(manifest = marked, manifestText = { it.replace("\"format\": 1", "\"format\": 2") })
                    },
                "a blank description" to
                    Cell("live.json: description: blank") {
                        pulled(manifestText = { it.replace(description, "\"description\": \" \"") })
                    },
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    @Test
    fun `a refusal of the log names where and why, and nothing of the input`() {
        val log = Tokens.materializeSession(observeTap.resolve(ReplayFiles.SESSION).readText())
        val next =
            SessionCodec()
                .read(log.toByteArray())
                .records
                .last()
                .seq + 1
        val line = next + 1
        val turn = "\"type\":\"turn/start\","
        val third = "{\"seq\":3,"
        val notAsWritten = "session.jsonl is not as this build writes it,"
        val pruned = SnapshotMode.fixtures.resolve("prune-responses")
        val cells =
            mapOf(
                "a line that is not JSON" to
                    Cell("session.jsonl line $line does not decode") {
                        pulled(session = { it + "{\"seq\":$next,\"time\":0,\"note\":\"run with $MARK\"\n" })
                    },
                "a record with a field it does not have" to
                    Cell("session.jsonl line $line does not decode") {
                        val data = "{\"kind\":\"USER\",\"parts\":[],\"$MARK\":\"$MARK\"}"
                        pulled(session = { it + record(next, "user/message", data) + "\n" })
                    },
                "a record of an unknown type" to
                    Cell("session.jsonl line $line: a record of a type this build does not know") {
                        pulled(session = { it + record(next, "x/$MARK", "{}") + "\n" })
                    },
                "a record written otherwise" to
                    Cell("$notAsWritten at record seq 3 (inbox/spliced), its layout") {
                        pulled(session = { it.replace("打开和张三的聊天", MARK).replace(third, "{\"seq\": 3,") })
                    },
                "a record with a default written out" to
                    Cell("$notAsWritten at record seq 4 (turn/start), a value") {
                        pulled(session = { it.replace(turn, "$turn\"ignorable\":false,") })
                    },
                "the user side" to
                    Cell("the user side (UserScript) cannot be given again: IllegalArgumentException") {
                        pulled(session = { log ->
                            edited(log, 3) { event ->
                                val spliced = event as InboxSpliced
                                val input = spliced.added.single()
                                spliced.copy(added = listOf(input, input.copy(parts = listOf(Part.Text(MARK)))))
                            }
                        })
                    },
                "the model side" to
                    Cell("the model side (ModelScript) cannot be given again: IllegalArgumentException") {
                        val other = { event: SessionEvent -> (event as AssistantMessage).copy(model = ModelId(MARK)) }
                        pulled(session = { log -> edited(log, 9, other) })
                    },
                "the device side" to
                    Cell("the device side (DeviceScript) cannot be given again: IllegalArgumentException") {
                        pulledFixture(temp, pruned, session = { log ->
                            edited(log, 19) { (it as ScreenFrame).copy(snapshotId = SnapshotId(MARK)) }
                        })
                    },
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    @Test
    fun `a refusal of the log holds no number of it the reader has not checked, nor one worked out from it`() {
        val log = Tokens.materializeSession(observeTap.resolve(ReplayFiles.SESSION).readText())
        val records = SessionCodec().read(log.toByteArray()).records
        val line = records.last().seq + 2
        val reply = records.first { it.event is AssistantMessage }.seq
        // Each value is one the reader takes as it is written: a seq before the order is checked, the
        // header's version, a reply's attempt.
        val cells =
            mapOf(
                SEQ_MARK to
                    Cell("session.jsonl line $line: a record of a type this build does not know") {
                        pulled(session = { it + record(SEQ_MARK, "x/unknown", "{}") + "\n" })
                    },
                VERSION_MARK to
                    Cell("session.jsonl line 1, the header: a format version this build does not read") {
                        pulled(session = { it.replaceFirst("\"version\":1,", "\"version\":$VERSION_MARK,") })
                    },
                ATTEMPT_MARK to
                    Cell("seq $reply: an attempt of the step after one that got nothing back") {
                        pulled(session = { text ->
                            edited(text, reply) { (it as AssistantMessage).copy(attempt = ATTEMPT_MARK.toInt()) }
                        })
                    },
                TWICE_MARK to
                    Cell("seq ${OPENED + 2}: a second outcome of an attempt of the step") {
                        pulled(session = { text ->
                            firstStep(text) { header ->
                                val answer = header.reply(TWICE_MARK, interrupted = false)
                                listOf(answer, answer, StepEnded(1, 1, StepOutcome.COMPLETED))
                            }
                        })
                    },
                BETWEEN_MARK to
                    Cell("seq ${OPENED + 3}: the failure of an attempt of the step, with records between it") {
                        pulled(session = { text ->
                            firstStep(text) { header ->
                                val input = InboxSpliced(InboxQueue.NEXT_TURN, removed = 0, added = listOf(followup))
                                val failed = AssistantAttempt(BETWEEN_MARK.toInt(), ModelErrorKind.NETWORK, "offline")
                                listOf(header.reply(BETWEEN_MARK, interrupted = true), input, failed)
                            }
                        })
                    },
            )
        val failures = cells.mapValues { (_, cell) -> refused(cell.dir()) }
        val missed =
            failures.filter { (mark, failure) ->
                val message = failure.message.orEmpty()
                cells.getValue(mark).want !in message ||
                    listOf(mark, mark - 1, mark + 1).any { it.toString() in message } ||
                    failure.cause != null ||
                    failure.suppressed.isNotEmpty()
            }
        assertEquals(emptyMap<Long, String>(), missed.mapValues { (_, failure) -> failure.toString() })
    }

    /** The log [text] up to its first step's request header, seq [OPENED], then the events of [tail]. */
    private fun firstStep(
        text: String,
        tail: (RequestHeader) -> List<SessionEvent>,
    ): String {
        val log = SessionCodec().read(text.toByteArray())
        val opened = log.records.filter { it.seq <= OPENED }
        val header = opened.last().event as RequestHeader
        val events = tail(header).mapIndexed { i, event -> SessionRecord(OPENED + 1 + i, 0, event) }
        return FixtureTexts.canonical(log.copy(records = opened + events))
    }

    private fun RequestHeader.reply(
        attempt: Long,
        interrupted: Boolean,
    ) = AssistantMessage(
        attempt.toInt(),
        provider,
        model,
        listOf(Part.Text("好的")),
        StopReason.END_TURN.takeUnless { interrupted },
        interrupted = interrupted,
    )

    private val followup = InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text("再看看李四")))

    /** The refusal [LiveLogSource.load] throws for [dir]. */
    private fun refused(dir: Path): IllegalArgumentException =
        assertThrows<IllegalArgumentException> {
            LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        }

    @Test
    fun `no piece of a long key spelled in the log comes back`() {
        // fix05 a2-r1 K2b: a parser's excerpt of the line, cut short, held a piece of the key that
        // redaction cannot see.
        val filler = "张".repeat(300)
        val spelled = "${BS}u006e" + LONG_KEY.drop(1)
        val leaked =
            (30..60 step 2)
                .associateWith { pad ->
                    val parts = "[{\"type\":\"text\",\"text\":\"$filler $spelled\"}]"
                    val data = "{\"kind\":\"USER\",\"parts\":$parts,\"zz\":\"${"x".repeat(pad)}\"}"
                    val line = record(32, "user/message", data)
                    val refused = refusal(pulled(session = { it + line + "\n" }), secrets = listOf(LONG_KEY))
                    (LONG_KEY.length downTo 6).flatMap { n -> LONG_KEY.windowed(n) }.firstOrNull { it in refused }
                }.filterValues { it != null }
        assertEquals(emptyMap<Int, String?>(), leaked)
    }

    @Test
    fun `neither the import's name nor its directory is in a refusal, nor a key in them`() {
        val dir = Files.createDirectory(temp.resolve("pulled-$KEY-$MARK"))
        Files.list(pulled()).use { it.toList() }.forEach { Files.move(it, dir.resolve(it.fileName)) }
        dir.resolve("notes.txt").writeText("x")
        val refused = refusal(dir, name = "$KEY-$MARK")
        val want =
            "${LiveLogSource.NOT_IMPORTED}: stray entries: 1 (an import directory holds live.json, session.jsonl, " +
                "blobs only)"
        assertEquals(want, refused)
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
    fun `a recording that differs from the phone's log is named by its record, not its text`() {
        val dir = pulled(session = { it.replace("已点击 @e3。", "已点击 @e3。$MARK") })
        val source = LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        val target = temp.resolve("sessions").resolve(NAME)
        val failure =
            assertThrows<IllegalStateException> {
                runTest { SessionRecorder.record(this, source, target, temp.resolve("work"), gitleaks()) }
            }
        val message = failure.message.orEmpty()
        assertTrue("first difference: record seq 26 (tool/result), a value" in message, message)
        assertFalse(MARK in message || "已点击" in message, message)
        assertFalse(target.exists())
    }

    private companion object {
        const val NAME = "web-cart"
        const val KEY = "not-a-real-key"
        val KEYS = listOf(KEY)

        /** A record's seq, an unsupported format version and replies' attempts, each its own number. */
        const val SEQ_MARK = 59_162_407_318L
        const val VERSION_MARK = 761_208_349L
        const val ATTEMPT_MARK = 671_493_827L
        const val TWICE_MARK = 682_514_937L
        const val BETWEEN_MARK = 693_725_041L

        /** The seq of observe-tap's first request header, after its first step's start. */
        const val OPENED = 8L

        /** Letters and hyphens, so that it can be a record type too. */
        const val MARK = "synthetic-marker-qz"

        /** A backslash, so that an escape is spelled out in the test data and not in this file. */
        const val BS = "\\"

        /** A key long enough that a parser's excerpt can cut it; its first letter is spelled escaped. */
        const val LONG_KEY = "nZqXwVbJpLkMrTsYdGfHcQvBqWeRtYuIoPaSdFgHjKlZx"
    }
}
