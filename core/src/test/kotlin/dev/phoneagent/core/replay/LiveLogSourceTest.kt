package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.ScreenGate
import dev.phoneagent.core.agent.ScreenJudgment
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SCREEN_JUDGMENT_TOOL
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.SideOutcome
import dev.phoneagent.core.session.SideRequest
import dev.phoneagent.core.session.SideResponse
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.PRODUCT_OWN_LABELS
import dev.phoneagent.core.testing.PRODUCT_OWN_PACKAGES
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * The live import. Each authored fixture, pulled as a phone's log would be, records as itself; what
 * replay cannot give again, and every directory or log the import does not trust, is refused before
 * anything runs, with its reason and never a key. gitleaks is a fake that finds nothing.
 */
class LiveLogSourceTest {
    @TempDir
    lateinit var temp: Path

    private val sessions: Path get() = temp.resolve("sessions")

    private fun fixture(name: String): Path = SnapshotMode.fixtures.resolve(name)

    private fun authored(): List<Path> =
        Files
            .list(SnapshotMode.fixtures)
            .use { dirs -> dirs.filter { it.isDirectory() }.sorted().toList() }
            .filter {
                ReplayFiles
                    .scenario(
                        it.resolve(ReplayFiles.SCENARIO).readText(),
                    ).recording == Recording.AUTHORED
            }

    /** [fixture] pulled as a phone's session ([pulledFixture]), changed by [manifest] and [session]. */
    private fun pulled(
        fixture: Path,
        manifest: (LiveManifest) -> LiveManifest = { it },
        session: (String) -> String = { it },
    ): Path = pulledFixture(temp, fixture, manifest, session = session)

    /** The log [text] with each record passed through [edit], written as this build writes it. */
    private fun edited(
        text: String,
        edit: (SessionRecord) -> SessionRecord,
    ): String {
        val log = SessionCodec().read(text.toByteArray())
        return FixtureTexts.canonical(log.copy(records = log.records.map(edit)))
    }

    /** An edit for [edited]: the record at [seq] gets its event changed by [edit], the others stay. */
    private fun at(
        seq: Long,
        edit: (SessionEvent) -> SessionEvent,
    ): (SessionRecord) -> SessionRecord =
        { record ->
            if (record.seq ==
                seq
            ) {
                record.copy(event = edit(record.event))
            } else {
                record
            }
        }

    private fun records(fixture: Path): List<SessionRecord> =
        SessionCodec()
            .read(Tokens.materializeSession(fixture.resolve(ReplayFiles.SESSION).readText()).toByteArray())
            .records

    private fun gitleaks(): Path {
        val script = temp.resolve("gitleaks")
        if (!script.exists()) {
            script.writeText("#!/bin/sh\nexit 0\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    private fun record(
        source: RecordingSource,
        dir: Path,
        gitleaks: Path? = gitleaks(),
    ) = runTest { SessionRecorder.record(this, source, dir, temp.resolve("work"), gitleaks) }

    /**
     * Every path under [root]: a file's text (a blob's SHA-256), `""` for a directory; `null` when
     * [root] does not exist.
     */
    private fun tree(root: Path): Map<String, String>? =
        if (!root.exists()) {
            null
        } else {
            Files.walk(root).use { it.toList() }.associate { path ->
                val name = root.relativize(path).toString()
                name to
                    when {
                        path.isDirectory() -> ""
                        name.startsWith(ReplayFiles.BLOBS) -> ReplayFiles.sha256(path.readBytes())
                        else -> path.readText()
                    }
            }
        }

    /** Why [LiveLogSource.load] refused [dir], or `"loaded"` when it did not. */
    private fun refusal(
        dir: Path,
        name: String = NAME,
        secrets: List<String> = KEYS,
        unclassified: List<String> = emptyList(),
    ): String =
        try {
            LiveLogSource.load(dir, name, secrets, SAME_BUILD, unclassified).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the cell checks.
            refused.message.orEmpty()
        }

    /** The cells of [cells] whose refusal does not hold their key, with the refusal they got. */
    private fun missed(cells: Map<String, () -> String>): Map<String, String> =
        cells.mapValues { (_, cell) -> cell() }.filter { (want, got) -> want !in got || KEY in got }

    /**
     * An authored fixture's `scenario.json` [text] as its import writes it: `live`, the owners a
     * phone judged with in place of the ones the scenario names, and live.json's commit last.
     */
    private fun liveScenario(text: String): String {
        val owners = { name: String, values: Set<String> ->
            "\"$name\": [\n" + values.joinToString(",\n") { "            \"$it\"" } + "\n        ]"
        }
        val authored = ReplayFiles.scenario(text).assembly
        val replaced =
            listOf(
                owners("ownPackages", authored.ownPackages) to owners("ownPackages", PRODUCT_OWN_PACKAGES),
                owners("ownLabels", authored.ownLabels) to owners("ownLabels", PRODUCT_OWN_LABELS),
            ).fold(text) { scenario, (was, now) ->
                assertEquals(2, scenario.split(was).size, scenario)
                scenario.replace(was, now)
            }
        return replaced.replace("\"authored\"", "\"live\"").removeSuffix("\n}\n") +
            ",\n    \"commit\": \"$PULLED_COMMIT\"\n}\n"
    }

    /**
     * [text] with each blob name of [fixture] replaced by the name of the frame a phone gives for
     * it ([pulledFrame]).
     */
    private fun framesPulled(
        fixture: Path,
        text: String,
    ): String {
        val blobs = fixture.resolve(ReplayFiles.BLOBS)
        val frames = if (blobs.isDirectory()) Files.list(blobs).use { it.toList() } else emptyList()
        return frames.fold(text) { renamed, blob ->
            renamed.replace(blob.name, ReplayFiles.sha256(pulledFrame(blob.readBytes())))
        }
    }

    /** Whether [fixture]'s session calls `phone_wait` with `condition=stable`. */
    private fun waitsForStable(fixture: Path): Boolean =
        fixture.resolve(ReplayFiles.SESSION).readText().lineSequence().filter { it.isNotBlank() }.any { line ->
            val record = Json.parseToJsonElement(line).jsonObject
            val call = record["data"]?.jsonObject?.get("call") as? JsonObject
            record["type"]?.jsonPrimitive?.content == "tool/call" &&
                call?.get("name")?.jsonPrimitive?.content == "phone_wait" &&
                call["args"]
                    ?.jsonObject
                    ?.get("condition")
                    ?.jsonPrimitive
                    ?.content == "stable"
        }

    /**
     * What a refusal of [fixture] imported as a phone's log must hold, empty when it imports: a
     * stable wait needs device facts the phone does not log; the log keeps in full a screen
     * withheld from the model, and one nobody judged that the phone's screen judgment withholds
     * (judged here as a read with the owners the phone judges with and the fixture's tuning).
     */
    private fun refusedFor(fixture: Path): List<String> {
        val text = fixture.resolve(ReplayFiles.SESSION).readText()
        val records = SessionCodec().read(Tokens.materializeSession(text).toByteArray()).records
        val tuning =
            PolicyPins.tuning(
                ReplayFiles
                    .load(fixture)
                    .scenario.assembly.tuning,
            )
        val rules = PolicyRules(PRODUCT_OWN_PACKAGES, PRODUCT_OWN_LABELS, tuning)
        val read =
            ToolCall(
                ToolCallId("read"),
                ReplayHarness.TASK,
                ReplayHarness.SESSION,
                SCREEN_JUDGMENT_TOOL,
                JsonObject(emptyMap()),
                "a read",
            )
        val withheld = { screen: ScreenSnapshot ->
            ScreenGate(rules.resolver, rules.engine).judge(read, screen, records) is ScreenJudgment.Withheld
        }
        return listOfNotNull(
            "phone_wait condition=stable: awaitChange is never logged".takeIf { waitsForStable(fixture) },
            "screen/judged WITHHELD".takeIf {
                records.any { record -> (record.event as? ScreenJudged)?.outcome == JudgmentOutcome.WITHHELD }
            },
            "a screen nobody judged that the screen judgment withholds".takeIf {
                ScreenReads.unjudged(records).any { unjudged -> withheld(unjudged.screen) }
            },
        )
    }

    /**
     * The phone's log holds what a reply's `{{fromRequest:…}}` template resolved to, never the
     * template, and its frames are images ([pulledFrame]): the recording keeps the values and the
     * frames, and `scenario.json` the owners the phone judged with ([onPhone]); the rest is the
     * fixture. A fixture a phone's log cannot give again or a live fixture may not keep
     * ([refusedFor]) is refused when imported as a phone log, maybe for more than that (a screen
     * withheld while it waited for a stable screen is refused as well), so the refusal is checked
     * to hold each of its reasons, among others.
     */
    @TestFactory
    fun `each authored fixture pulled as a phone log records as itself or is refused`(): List<DynamicTest> =
        authored().map { fixture -> dynamicTest(fixture.name) { roundTrip(fixture) } }

    @Test
    fun `an authored fixture naming owners of its own pulled as a phone log records with the phone's`() {
        // A scenario may name its own owners; a phone's log is judged with the app's.
        val observeTap = fixture("observe-tap")
        val fixture = temp.resolve("custom").resolve(observeTap.name)
        Files.createDirectories(fixture.parent)
        Files.walk(observeTap).use { paths ->
            paths.forEach { Files.copy(it, fixture.resolve(observeTap.relativize(it).toString())) }
        }
        val scenario = fixture.resolve(ReplayFiles.SCENARIO)
        val labels = { label: String -> "\"ownLabels\": [\n            \"$label\"\n        ]" }
        val text = scenario.readText()
        assertEquals(2, text.split(labels("PhoneAgent")).size, text)
        scenario.writeText(text.replace(labels("PhoneAgent"), labels(AUTHOR_LABEL)))
        assertEquals(setOf(AUTHOR_LABEL), ReplayFiles.scenario(scenario.readText()).assembly.ownLabels)
        roundTrip(fixture)
    }

    /** [fixture] pulled as a phone log records as itself, or is refused for each of [refusedFor]. */
    private fun roundTrip(fixture: Path) {
        val name = "live-${fixture.name}"
        val dir = pulled(fixture)
        val reasons = refusedFor(fixture)
        if (reasons.isNotEmpty()) {
            val rejected = refusal(dir, name)
            assertTrue(rejected.startsWith(LiveLogSource.NOT_IMPORTED), rejected)
            assertEquals(emptyList<String>(), reasons.filter { it !in rejected }, rejected)
            return
        }
        val source = LiveLogSource.load(dir, name, KEYS, SAME_BUILD)
        record(source, sessions.resolve(name))
        val want =
            tree(fixture)?.entries?.associate { (file, text) ->
                val wanted =
                    when (file) {
                        ReplayFiles.SCENARIO -> liveScenario(text)
                        ReplayFiles.SESSION -> TEMPLATE.replace(text) { RESOLVED.getValue(fixture.name) }
                        else -> text
                    }
                framesPulled(fixture, file) to framesPulled(fixture, wanted)
            }
        assertEquals(want, tree(sessions.resolve(name)))
    }

    @Test
    fun `a live source is live and keeps the run's keys`() {
        val source = LiveLogSource.load(pulled(fixture("observe-tap")), NAME, KEYS, SAME_BUILD)
        assertEquals(Recording.LIVE, source.recording)
        assertEquals(KEYS, source.secrets, "the recorder redacts and counts them")
    }

    @Test
    fun `a recording that is not the phone's session is not installed`() {
        val dir = pulled(fixture("observe-tap"), session = { it.replace("已点击 @e3。", "已点击 @e4。") })
        val source = LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD)
        val failure = assertThrows<IllegalStateException> { record(source, sessions.resolve(NAME)) }
        val message = failure.message.orEmpty()
        assertTrue("the session is not the one the phone logged" in message, message)
        assertTrue("first difference: record seq 27 (tool/result)" in message, message)
        assertNull(tree(sessions), "nothing is installed")
    }

    @Test
    fun `without gitleaks a live import is not installed`() {
        val source = LiveLogSource.load(pulled(fixture("observe-tap")), NAME, KEYS, SAME_BUILD)
        val failure = assertThrows<IllegalStateException> { record(source, sessions.resolve(NAME), gitleaks = null) }
        assertTrue("gitleaks is not installed" in failure.message.orEmpty(), failure.message)
        assertNull(tree(sessions), "nothing is installed")
    }

    @Test
    fun `a directory that is not a pulled session is refused`() {
        val observeTap = fixture("observe-tap")
        val pruned = fixture("prune-responses")
        val cells =
            mapOf<String, () -> String>(
                "not a directory" to { refusal(temp.resolve("nowhere")) },
                "stray entries: 1" to {
                    refusal(pulled(observeTap).also { it.resolve("notes.txt").writeText("x") })
                },
                "live.json is missing" to {
                    refusal(pulled(observeTap).also { Files.delete(it.resolve(LiveLogSource.MANIFEST)) })
                },
                "session.jsonl is missing" to {
                    refusal(pulled(observeTap).also { Files.delete(it.resolve(ReplayFiles.SESSION)) })
                },
                "blobs/ holds entries whose content does not match their name: 1" to {
                    refusal(pulled(pruned).also { blobs(it).first().writeBytes(byteArrayOf(1)) })
                },
                "the log references blobs that blobs/ does not hold: 1, the first at seq 19" to {
                    refusal(pulled(pruned).also { Files.delete(blobs(it).first()) })
                },
                "blobs/ holds entries the log does not reference: 1" to {
                    val stray = byteArrayOf(1, 2, 3)
                    refusal(
                        pulled(pruned).also {
                            it.resolve(ReplayFiles.BLOBS).resolve(ReplayFiles.sha256(stray)).writeBytes(stray)
                        },
                    )
                },
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    /** [fixture] pulled, with its `live.json` text changed by [edit]. */
    private fun manifestEdited(
        fixture: Path,
        edit: (String) -> String,
    ): Path {
        val dir = pulled(fixture)
        val manifest = dir.resolve(LiveLogSource.MANIFEST)
        manifest.writeText(edit(manifest.readText()))
        return dir
    }

    private fun blobs(dir: Path): List<Path> = Files.list(dir.resolve(ReplayFiles.BLOBS)).use { it.toList().sorted() }

    @Test
    fun `a key of the run anywhere is refused and never named`() {
        val observeTap = fixture("observe-tap")
        val cells =
            mapOf<String, () -> String>(
                "keys of the run are in session.jsonl: {{credential:1}} 1 time(s)" to {
                    refusal(pulled(observeTap, session = { it.replace("已经打开了和张三的聊天。", "$KEY 已经打开了。") }))
                },
                "keys of the run are in live.json: {{credential:1}} 1 time(s)" to {
                    refusal(pulled(observeTap, manifest = { it.copy(description = "run with $KEY") }))
                },
                // Escaped where the check reads the raw text; the refusal does not quote the value.
                "live.json: pool: not one of its values" to {
                    val escaped = "${BS}u006e" + KEY.drop(1)
                    refusal(manifestEdited(observeTap) { it.replace("\"pool\": \"tuning\"", "\"pool\": \"$escaped\"") })
                },
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    @Test
    fun `live json and a log the import does not trust are refused`() {
        val observeTap = fixture("observe-tap")
        val unknown = """{"seq":33,"time":0,"type":"x/unknown","data":{}}"""
        val cells =
            mapOf<String, () -> String>(
                "live.json: the top level: fields this build does not read: 1" to {
                    refusal(manifestEdited(observeTap) { it.replaceFirst("{", "{\"extra\": 1,") })
                },
                "live.json: format: not the format this build reads (1)" to
                    { refusal(manifestEdited(observeTap) { it.replace("\"format\": 1", "\"format\": 2") }) },
                "live.json: description: blank" to {
                    refusal(
                        manifestEdited(
                            observeTap,
                        ) { it.replace(Regex("\"description\": \"[^\"]*\""), "\"description\": \" \"") },
                    )
                },
                "session.jsonl line 34 does not decode" to {
                    refusal(
                        pulled(observeTap, session = { it + "not json\n" }),
                    )
                },
                "session.jsonl: the last line is torn" to {
                    refusal(pulled(observeTap, session = { it.removeSuffix("\n") }))
                },
                "session.jsonl: records of unknown types [33]" to {
                    refusal(
                        pulled(observeTap, session = {
                            it +
                                unknown.replace(",\"data\"", ",\"ignorable\":true,\"data\"") +
                                "\n"
                        }),
                    )
                },
                "session.jsonl line 34: a record of a type this build does not know" to
                    { refusal(pulled(observeTap, session = { it + unknown + "\n" })) },
                "session.jsonl is not as this build writes it, at record seq 3 (inbox/spliced), its layout" to {
                    refusal(pulled(observeTap, session = { it.replace("{\"seq\":3,", "{\"seq\": 3,") }))
                },
                "session.jsonl is not as this build writes it, at the header, its layout" to {
                    refusal(pulled(observeTap, session = { it.replace("\n", "\r\n") }))
                },
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
        val layout = refusal(pulled(observeTap, session = { it.replace("{\"seq\":3,", "{\"seq\": 3,") }))
        assertFalse("打开和张三的聊天" in layout, "only where the log differs is named: $layout")
    }

    @Test
    fun `what the run must not be is refused, all reasons at once`() {
        val dir =
            pulled(
                fixture("observe-tap"),
                manifest = { it.copy(pool = LivePool.HELDOUT, mode = LiveMode.A, emulator = false) },
            )
        val refused = refusal(dir, name = "observe-tap", unclassified = listOf("tool/result .x leaf"))
        val reasons =
            listOf(
                "${LiveLogSource.NOT_IMPORTED}: ",
                "pool heldout: held-out tasks stay out of CI",
                "mode A: the phone ran a computer's task",
                "a real device: its screens may show the owner's data",
                "tool/result .x leaf has no class in normalized-fields.txt",
                "the name is an authored fixture's name",
            )
        assertEquals(reasons, reasons.filter { it in refused }, refused)
        assertTrue(refused.startsWith(reasons.first()) && dir.toString() !in refused, refused)
    }

    @Test
    fun `each refusal alone is enough`() {
        val observeTap = fixture("observe-tap")
        val cells =
            mapOf<String, () -> String>(
                "pool heldout" to { refusal(pulled(observeTap, manifest = { it.copy(pool = LivePool.HELDOUT) })) },
                "mode A" to { refusal(pulled(observeTap, manifest = { it.copy(mode = LiveMode.A) })) },
                "a real device" to { refusal(pulled(observeTap, manifest = { it.copy(emulator = false) })) },
                "has no class in normalized-fields.txt" to {
                    refusal(pulled(observeTap), unclassified = listOf("tool/result .x leaf"))
                },
                "the name is an authored fixture's name" to { refusal(pulled(observeTap), name = "observe-tap") },
                "seq 10: phone_wait condition=stable: awaitChange is never logged" to {
                    val stable = buildJsonObject { put("condition", "stable") }
                    val waits =
                        at(10) { event ->
                            val recorded = event as ToolCallRecorded
                            recorded.copy(call = recorded.call.copy(name = "phone_wait", args = stable))
                        }
                    refusal(pulled(observeTap, session = { edited(it, waits) }))
                },
                "the user side (UserScript) cannot be given again: IllegalArgumentException" to {
                    val twice = at(3) { event -> (event as InboxSpliced).let { it.copy(added = it.added + it.added) } }
                    refusal(pulled(observeTap, session = { edited(it, twice) }))
                },
                "a live import needs the run's keys ($KEY_VARIABLE)" to
                    { refusal(pulled(observeTap), secrets = emptyList()) },
                "a live import needs the run's keys ($KEY_VARIABLE), none blank" to {
                    refusal(pulled(observeTap), secrets = listOf(" "))
                },
            )
        assertEquals(emptyMap<String, String>(), missed(cells))
    }

    /** A `tool/call` of [tool] as call-9 (the log's first call, renamed), waiting for [condition] of 张三. */
    private fun waits(
        records: List<SessionRecord>,
        condition: String,
        tool: String,
    ): ToolCallRecorded {
        val call = records.firstNotNullOf { (it.event as? ToolCallRecorded)?.call }
        val args =
            buildJsonObject {
                put("condition", condition)
                put("text", "张三")
            }
        return ToolCallRecorded(call.copy(id = ToolCallId("call-9"), name = tool, args = args))
    }

    /** The `tool/result` of call-9 by [tool], whose details say whether it [met] its condition. */
    private fun waited(
        met: Boolean,
        tool: String,
    ) = ToolResultRecorded(
        ToolCallId("call-9"),
        tool,
        ToolResult(
            if (met) ToolStatus.OK else ToolStatus.ERROR,
            listOf(Part.Text("等了 10 秒")),
            buildJsonObject {
                put("met", met)
            },
        ),
    )

    /** The records of observe-tap with [events] appended. */
    private fun observeTapWith(vararg events: SessionEvent): List<SessionRecord> {
        val records = records(fixture("observe-tap"))
        return records + events.mapIndexed { i, event -> SessionRecord(records.size + 1L + i, 0, event) }
    }

    /** The seq of the first event [observeTapWith] appends. */
    private val appended: Long get() = records(fixture("observe-tap")).size + 1L

    private val header: RequestHeader get() =
        records(
            fixture("observe-tap"),
        ).firstNotNullOf { it.event as? RequestHeader }

    @Test
    fun `what replay cannot give again is refused at its seq`() {
        val first = appended
        val waitFor = { condition: String, tool: String -> waits(records(fixture("observe-tap")), condition, tool) }
        val stable = "seq $first: phone_wait condition=stable: awaitChange is never logged"
        val unmet = "seq ${first + 1}: phone_wait did not meet its condition: its reads depend on the device"
        val side =
            SideRequest(ModelRole.LIGHT, header.provider, header.model, header.protocol, header.toRequest(emptyList()))
        val cells =
            mapOf(
                "the log as it is" to (observeTapWith() to emptyList()),
                "side/request" to
                    (observeTapWith(side) to listOf("seq $first: side/request: replay answers the main requests only")),
                "side/response" to (
                    observeTapWith(SideResponse(SideOutcome.Failed(ModelErrorKind.NETWORK, "offline"))) to
                        listOf("seq $first: side/response: replay answers the main requests only")
                ),
                "session/resumed" to (
                    observeTapWith(SessionResumed(droppedTailBytes = 0)) to
                        listOf("seq $first: session/resumed: a new runtime took the log over")
                ),
                "stable" to (observeTapWith(waitFor("stable", WAIT)) to listOf(stable)),
                "stable, met" to (observeTapWith(waitFor("stable", WAIT), waited(met = true, WAIT)) to listOf(stable)),
                "stable, not met: one reason" to
                    (observeTapWith(waitFor("stable", WAIT), waited(met = false, WAIT)) to listOf(stable)),
                "appear, met" to (observeTapWith(waitFor("appear", WAIT), waited(met = true, WAIT)) to emptyList()),
                "appear, not met" to
                    (observeTapWith(waitFor("appear", WAIT), waited(met = false, WAIT)) to listOf(unmet)),
                "disappear, not met" to
                    (observeTapWith(waitFor("disappear", WAIT), waited(met = false, WAIT)) to listOf(unmet)),
                "another tool with condition stable" to
                    (observeTapWith(waitFor("stable", "phone_observe")) to emptyList()),
                "another tool's result with met false" to (
                    observeTapWith(waitFor("appear", WAIT), waited(met = false, "phone_observe")) to emptyList()
                ),
            )
        assertEquals(cells.mapValues { it.value.second }, cells.mapValues { LiveLogSource.refusals(it.value.first) })
    }

    @Test
    fun `a log without a request or with requests to two models is refused, naming what differs`() {
        val two = { differ: String ->
            "request/header of 2 models, differing in $differ: one model per session is replayable"
        }
        val cells =
            mapOf(
                "no request/header" to (
                    observeTapWith().filter { it.event !is RequestHeader } to
                        listOf("no request/header: the log sent no request")
                ),
                "the same model with other settings" to
                    (observeTapWith(header.copy(maxOutputTokens = 99)) to emptyList()),
                "another model" to
                    (observeTapWith(header.copy(model = ModelId("other-model"))) to listOf(two("model"))),
                "another provider of the same model" to
                    (observeTapWith(header.copy(provider = ProviderId("other-provider"))) to listOf(two("provider"))),
                // The same provider and model over another protocol is another model.
                "the same provider and model over another protocol" to
                    (observeTapWith(header.copy(protocol = ModelProtocol.OPENAI_RESPONSES)) to listOf(two("protocol"))),
                "another provider and model" to (
                    observeTapWith(
                        header.copy(provider = ProviderId("other-provider"), model = ModelId("other-model")),
                    ) to
                        listOf(two("provider and model"))
                ),
            )
        assertEquals(cells.mapValues { it.value.second }, cells.mapValues { LiveLogSource.refusals(it.value.first) })
    }

    @Test
    fun `the key comes from PA_EVAL_API_KEY`() {
        assertEquals(listOf(KEY), LiveLogSource.keys(mapOf(LiveLogSource.KEY_VARIABLE to KEY, "OTHER" to "x")))
    }

    @Test
    fun `no key or a blank one fails loudly`() {
        val environments = listOf(emptyMap(), mapOf("OTHER" to KEY), mapOf(LiveLogSource.KEY_VARIABLE to " "))
        val failures =
            environments.map {
                assertThrows<IllegalStateException> {
                    LiveLogSource.keys(
                        it,
                    )
                }.message.orEmpty()
            }
        assertEquals(
            environments.map { true },
            failures.map { "PA_EVAL_API_KEY is not set" in it },
            failures.toString(),
        )
    }

    private companion object {
        const val NAME = "web-cart"
        const val KEY = "not-a-real-key"
        const val KEY_VARIABLE = LiveLogSource.KEY_VARIABLE
        val KEYS = listOf(KEY)
        const val WAIT = "phone_wait"

        /** An authored fixture's own label, which no build of the app has, synthetic. */
        const val AUTHOR_LABEL = "Synthetic author label"

        /** A backslash, so that an escape is spelled out in the test data and not in this file. */
        const val BS = "\\"

        /** A `{{fromRequest:…}}` template as a fixture's `session.jsonl` spells it. */
        val TEMPLATE = Regex("\\{\\{fromRequest:[^}]*}}")

        /**
         * What each fixture's templates resolve to: observe-tap taps 张三's row, @e3 ("已点击 @e3。"),
         * refused-and-moved's tap by ref goes to the same row, and late-page-new-app and
         * late-read-unfinished tap Settings' search bar, @e2.
         */
        val RESOLVED =
            mapOf(
                "observe-tap" to "e3",
                "refused-and-moved" to "e3",
                "late-page-new-app" to "e2",
                "late-read-unfinished" to "e2",
            )
    }
}
