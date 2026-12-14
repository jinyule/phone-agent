package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.ScreenGate
import dev.phoneagent.core.agent.ScreenJudgment
import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ModelCapabilities
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SCREEN_JUDGMENT_TOOL
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionResumed
import dev.phoneagent.core.session.SideRequest
import dev.phoneagent.core.session.SideResponse
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.tool.ToolCall
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readBytes

/** The task pool a live run's task is from. Only the tuning pool is imported. */
@Serializable
enum class LivePool {
    @SerialName("tuning")
    TUNING,

    @SerialName("heldout")
    HELDOUT,
}

/** How the eval drove a live run. Only mode B's phone log is imported. */
@Serializable
enum class LiveMode {
    /** The computer runs the loop; the phone executes its tools over MCP. */
    A,

    /** The phone runs the whole task. */
    B,
}

/**
 * `live.json`, put next to the pulled `session.jsonl` by whoever pulled it: what a live fixture's
 * `scenario.json` needs that the phone's log does not say. It must be as [encode] writes it, byte
 * for byte: `Json { prettyPrint = true; encodeDefaults = true }` (four-space indents, every field
 * in declaration order, defaults too, a string escaped only where JSON requires it), then one line
 * break. Anything else fails the import at its first difference: an escape JSON does not need (a
 * key spelled with JSON's unicode escapes would pass the key check, which reads the raw text, and
 * decode to the key), a duplicate or missing field, another layout. An unknown field or a value out
 * of range fails the decoding before that.
 *
 * @property format layout version of this file, [FORMAT].
 * @property pool the pool of the run's task; a held-out task is refused.
 * @property mode how the eval drove the run; mode A is refused.
 * @property emulator whether the run was on an emulator; a real device is refused, its screens may
 *   show the owner's data.
 * @property description what the fixture shows, for reviewers: what it brings that the authored
 *   fixtures do not.
 * @property commit the full git commit the phone's APK was built from, a SHA-1 in 40 lowercase hex
 *   digits ([FULL_COMMIT]); `scenario.json` keeps it. The import refuses unless `core/src/main`,
 *   and the files the app's own packages and labels come from, are the same in it as in this
 *   checkout, which the `phoneagent.session-replay` convention finds with git ([LiveBuild]): the
 *   phone's log holds no request, and requests derived by another build may not be the ones the
 *   phone sent; nor does it say the owners. The convention reads it off its own line, as
 *   [encode] writes it: four spaces, `"commit": "<commit>",`.
 * @property capabilities the main model's capabilities; the log's `request/header` names the model.
 * @property assembly product settings of the run that differ from the defaults; its owners are the
 *   app's as this checkout gives them (the phone's build's, as [commit]'s check finds) and its
 *   tuning the one the log's `policy/rules` says, or the import refuses ([LiveAssembly.unbound]).
 * @property device the device side, `AppCatalog.apps()` included.
 */
@Serializable
data class LiveManifest(
    val format: Int,
    val pool: LivePool,
    val mode: LiveMode,
    val emulator: Boolean,
    val description: String,
    val commit: String,
    val capabilities: ModelCapabilities,
    val assembly: Assembly,
    val device: Device,
) {
    init {
        require(format == FORMAT) { "${LiveLogSource.MANIFEST} format $format; this build reads format $FORMAT" }
        require(description.isNotBlank()) { "${LiveLogSource.MANIFEST}: description must not be blank" }
        require(FULL_COMMIT.matches(commit)) { "${LiveLogSource.MANIFEST}: commit is not a full commit" }
    }

    companion object {
        /** The layout version this build reads. */
        const val FORMAT: Int = 1

        /**
         * A full commit, as `git rev-parse` prints it in a SHA-1 repository, this one's format: 40
         * lowercase hex digits.
         */
        val FULL_COMMIT: Regex = Regex("[0-9a-f]{40}")

        /** The one layout of `live.json`; unknown fields fail decoding (the default). */
        private val json =
            Json {
                prettyPrint = true
                encodeDefaults = true
            }

        /** The text of [manifest] as `live.json`: the only text the import reads. */
        fun encode(manifest: LiveManifest): String = json.encodeToString(serializer<LiveManifest>(), manifest) + "\n"

        /**
         * [text] decoded. Fails with [IllegalArgumentException] (a
         * [kotlinx.serialization.SerializationException] or a failed `require`) when it does not decode.
         */
        fun decode(text: String): LiveManifest = json.decodeFromString(serializer<LiveManifest>(), text)
    }
}

/**
 * A session a real model ran on an emulator in the eval's mode B, imported from the phone's log:
 * record mode runs it again on the JVM with the log's model replies, device reads and outcomes and
 * user side, as a replay takes them from a fixture; the model's capabilities, the assembly and the
 * device come from `live.json` ([LiveManifest]). The recording must come out as the log normalized
 * ([expected]), or it is not installed. Made by [load].
 */
@Suppress("LongParameterList") // One private constructor, called once by load with every argument named.
class LiveLogSource private constructor(
    override val name: String,
    override val description: String,
    override val commit: String,
    override val info: ModelInfo,
    override val task: ScenarioTask,
    override val assembly: Assembly,
    override val device: Device,
    override val secrets: List<String>,
    override val stimuli: List<Stimulus>,
    override val expected: String,
    private val requests: List<RecordedRequest>,
    private val script: List<ScriptedOutcome>,
    private val steps: Map<ToolCallId?, List<DeviceStep>>,
    private val blobs: Map<BlobRef, ByteArray>,
) : RecordingSource {
    override val recording: Recording get() = Recording.LIVE

    /** The log's replies in order; their templates are left to the recorder's [TemplatingModel] (N7). */
    override fun model(): ChatModel = ReplayChatModel(info, requests, script, resolves = false)

    /** The log's reads and outcomes, per call, as [ReplayScreen] gives a fixture's. */
    override fun screen(
        analyzer: SnapshotAnalyzer,
        currentCall: suspend () -> ToolCallId?,
    ): ScreenPort = ReplayScreen(device.surface, steps, blobs, analyzer, currentCall)

    companion object {
        /** The manifest's file name in an import directory. */
        const val MANIFEST: String = "live.json"

        /** How every refusal of [load] starts. */
        const val NOT_IMPORTED: String = "not imported"

        /** The environment variable with the run's key. */
        const val KEY_VARIABLE: String = "PA_EVAL_API_KEY"

        /** What an import directory may hold: the manifest, the log and, if it has frames, `blobs/`. */
        val KNOWN: Set<String> = setOf(MANIFEST, ReplayFiles.SESSION, ReplayFiles.BLOBS)

        private const val WAIT = "phone_wait"

        private const val USER_SIDE = "the user side (UserScript) cannot be given again"
        private const val MODEL_SIDE = "the model side (ModelScript) cannot be given again"
        private const val DEVICE_SIDE = "the device side (DeviceScript) cannot be given again"

        /**
         * The reason a screen withheld from the model is refused ([refusals]): the phone logs it in
         * full, and a fixture made from the log would keep its text.
         */
        private const val WITHHELD =
            "the log keeps the full screen the model was not shown, and a live fixture would keep it too"

        /**
         * The reason a screen nobody judged is refused when the runtime's screen judgment withholds
         * it ([refusals]): the phone logs it in full, as it does a withheld one.
         */
        private const val GATED =
            "a screen nobody judged that the screen judgment withholds: the log keeps it in full, and a live " +
                "fixture would keep it too"

        /** The reason a log with a screen nobody judged is refused when its assembly makes no policy. */
        private const val NO_GATE =
            "live.json: assembly makes no policy (own packages, own labels or tuning the rules refuse), so the " +
                "screens nobody judged cannot be judged"

        /** The call a screen read for no call is judged for ([gated]): the read after a resume. */
        private val NO_CALL = ToolCallId("no-call")

        /** The reason a request is refused when the log does not say whether it went out ([refusals]). */
        private const val UNPLACED = "whether it was sent cannot be told from the log"

        /** The reason a failure with records between it and its interrupted prefix is refused ([unplaced]). */
        private const val BETWEEN =
            "the log is valid, but current replay does not support records between a prefix and its failure"

        /** The reason a log the runtime stopped writing in is refused ([unfinished]). */
        private const val UNFINISHED =
            "the runtime stopped writing (a crash, or a stop past its deadline), and replay cannot end a run so"

        /** The reason a stop while a steer was cutting a request off is refused ([stopsInSteer]). */
        private const val STOP_IN_STEER =
            "a stop while a steer was cutting the request off, before the runtime took it: replay gives a stop only " +
                "where the runtime waits"

        /** The reason a stop with a steer in a retry, clearing it before the retry's reply, is refused. */
        private const val STOP_WITH_STEER_IN_RETRY =
            "a stop with a steer in a retry, the stop clearing the steer before the retry's interrupted reply: the " +
                "log does not tell whether the steer or the stop cut the retry off, and replay gives a stop only " +
                "where the runtime waits"

        /**
         * The run's keys, from [KEY_VARIABLE] in [environment]. Fails with [IllegalStateException]
         * when it is not set or blank: an import replaces the key and refuses a log that holds it.
         */
        fun keys(environment: Map<String, String> = System.getenv()): List<String> {
            val key = environment[KEY_VARIABLE]
            check(!key.isNullOrBlank()) {
                "$KEY_VARIABLE is not set: a live import needs the run's key, to refuse a log that holds it"
            }
            return listOf(key)
        }

        /**
         * The live session in [dir] (`live.json`, `session.jsonl`, `blobs/`), to record as the fixture
         * [name] with [secrets], the run's keys ([keys]); [build] is what the Gradle convention found
         * about the phone's build ([LiveImport.build]). Fails with [IllegalArgumentException],
         * [NOT_IMPORTED] and its reasons, with no cause. A reason is made of three things only
         * ([LiveDiagnostics]): a fixed reason, a place the import's own code found (a seq, a line and
         * column, a field path of [LiveManifest], a blob by number) and counts; never the input's
         * text or field names, anything of an exception's message or cause, [name] or [dir]:
         * - the directory: itself a link or not a directory; a stray file, a missing file, a link or
         *   a file of another type ([requireTypes]); a file that cannot be read, by its place
         *   ([readable]);
         * - a key anywhere in `live.json`, the log or the bytes of a blob, in the three spellings
         *   of [Credentials.redact] only (as written, or JSON-escaped once or twice): a key in
         *   another case, or split across values, is not seen. A blob is named by its number, a key
         *   by its placeholder;
         * - `live.json` that is not UTF-8 (where the bad bytes start), does not decode, or is not as
         *   [LiveManifest.encode] writes it, byte for byte;
         * - a log that does not decode, has records of unknown types or a torn last line, or is not
         *   as this build writes it (named by line or record, and whether a value or the layout);
         * - all at once: a held-out task, mode A, a real device, a build whose `core/src/main`, or
         *   files the app's own packages and labels come from, are not this checkout's, or that was
         *   not checked ([LiveBuild.refusals]), an assembly that is not the run's
         *   ([LiveAssembly.unbound]: owners that are not the app's, a tuning that is not the log's
         *   `policy/rules`), what replay cannot give again or a fixture may not keep ([refusals]: a
         *   request the log cannot tell was sent, a screen withheld from the model or nobody judged
         *   and withheld when judged with that assembly), a field of [unclassified] (no class in
         *   `normalized-fields.txt`), and [name] of an authored fixture; all before the session
         *   runs, so nothing is staged;
         * - what [UserScript], [ModelScript] and [DeviceScript] refuse, by the side and the class of
         *   the refusal ([LiveDiagnostics.script]);
         * - blobs that do not match their names, are missing or not referenced ([blobs]: counted,
         *   by the first seq that references one, never by a name), and blobs that are not the image
         *   the log says they are ([requireImages]): the pictures of the frames are reviewed by
         *   hand with the privacy checklist, which takes each blob for the image it was checked to
         *   be here.
         */
        @Suppress("SwallowedException") // A cause may quote the input; the reasons say what failed.
        fun load(
            dir: Path,
            name: String,
            secrets: List<String>,
            build: LiveBuild?,
            unclassified: List<String> = NormalizedFields.unclassified(),
        ): LiveLogSource {
            require(secrets.isNotEmpty() && secrets.none(String::isBlank)) {
                "$NOT_IMPORTED: a live import needs the run's keys ($KEY_VARIABLE), none blank"
            }
            return try {
                read(dir, name, secrets, build, unclassified)
            } catch (refused: IllegalArgumentException) {
                throw IllegalArgumentException("$NOT_IMPORTED: ${refused.message.orEmpty()}")
            }
        }

        /**
         * Why [records] cannot be recorded again on the JVM, or kept as a fixture, one line each,
         * empty when nothing is in the way: a `phone_wait` that waited for a stable screen
         * (`awaitChange` is never logged) or did not meet its condition (how many reads fit in the
         * wait depends on the device's delays); a screen withheld from the model (`screen/judged`
         * WITHHELD, whatever its rule and purpose: the log keeps the full screen, the most sensitive
         * ones there are, and a fixture would keep it too); a screen nobody judged that the
         * runtime's screen judgment withholds ([gated], judged with [assembly] and, for a read of no
         * call, [task] and [session]); a `side/request` or `side/response`
         * (replay answers the main requests only); a `session/resumed` (a new runtime took the log
         * over); a request the log cannot tell was sent ([unplaced]); no `request/header`, or
         * headers of more than one model (a provider, model and protocol: the same provider and
         * model over another protocol is another model), named by what differs and never by its
         * values.
         */
        fun refusals(
            records: List<SessionRecord>,
            assembly: Assembly = Assembly(),
            task: TaskId = ReplayHarness.TASK,
            session: SessionId = ReplayHarness.SESSION,
        ): List<String> {
            val refused = mutableListOf<String>()
            val stable = mutableSetOf<ToolCallId>()
            for (record in records) {
                val event = record.event
                val at = "seq ${record.seq}"
                when {
                    event is SideRequest -> {
                        refused += "$at: side/request: replay answers the main requests only"
                    }

                    event is SideResponse -> {
                        refused += "$at: side/response: replay answers the main requests only"
                    }

                    event is SessionResumed -> {
                        refused += "$at: session/resumed: a new runtime took the log over"
                    }

                    event is ToolCallRecorded && event.call.name == WAIT && condition(event) == "stable" -> {
                        stable += event.call.id
                        refused += "$at: phone_wait condition=stable: awaitChange is never logged"
                    }

                    event is ToolResultRecorded &&
                        event.name == WAIT &&
                        event.callId !in stable &&
                        event.result.details?.get("met") == JsonPrimitive(false) -> {
                        refused += "$at: phone_wait did not meet its condition: its reads depend on the device"
                    }
                }
            }
            refused += withheld(records)
            refused += gated(records, assembly, task, session)
            refused += unplaced(records)
            refused += unfinished(records)
            refused += stopsInSteer(records)
            val models = records.mapNotNull { (it.event as? RequestHeader)?.let(::refOf) }.distinct()
            if (models.isEmpty()) refused += "no request/header: the log sent no request"
            if (models.size > 1) {
                val differ =
                    listOfNotNull(
                        "provider".takeIf { models.distinctBy(ModelRef::provider).size > 1 },
                        "model".takeIf { models.distinctBy(ModelRef::model).size > 1 },
                        "protocol".takeIf { models.distinctBy(ModelRef::protocol).size > 1 },
                    )
                refused +=
                    "request/header of ${models.size} models, differing in ${differ.joinToString(" and ")}: " +
                    "one model per session is replayable"
            }
            return refused
        }

        /** The screens of [records] withheld from the model, each at the seq of its `screen/judged`. */
        private fun withheld(records: List<SessionRecord>): List<String> =
            records
                .filter { (it.event as? ScreenJudged)?.outcome == JudgmentOutcome.WITHHELD }
                .map { "seq ${it.seq}: screen/judged WITHHELD: $WITHHELD" }

        /**
         * The screens of [records] nobody judged ([ScreenReads.unjudged]) that the runtime would have
         * withheld, each at the seq of the record that keeps it: judged as the runtime judges a
         * screen a tool read ([ScreenGate.judge], the PolicyEngine and IntentResolver of [assembly]
         * as replay assembles them), on the log up to that record, for the call it was read for
         * (its `tool/call`), or for a call of [task] and [session] with no `tool/call`, read after a
         * resume, which belongs to none ([ScreenGate] judges it as a [SCREEN_JUDGMENT_TOOL] call
         * either way). The read is refused whether or not that judgment is what the runtime would
         * decide later in the log: the screen is in the log in full. [NO_GATE] when there is a
         * screen to judge and [assembly] makes no policy; none for a log that does not start with
         * `task/start` ([read] refuses it). [read] refuses, with these, an [assembly] that is not
         * the run's ([LiveAssembly.unbound]) and a build whose owners may not be this checkout's
         * ([LiveBuild]), so a judgment with a tuning other than the phone's never lets a session
         * through, nor one with other owners while the APK was built from a clean checkout of the
         * commit `live.json` names and the app's tests passed on it ([LiveAssembly]). Under the
         * current rules a read's judgment depends on the screen and the assembly only: the level,
         * the task, the call and the approvals in the log do not change it. Once the judgment of a
         * read takes one of them, this needs cases that set it.
         */
        private fun gated(
            records: List<SessionRecord>,
            assembly: Assembly,
            task: TaskId,
            session: SessionId,
        ): List<String> {
            val unjudged = ScreenReads.unjudged(records)
            // A log that does not start with task/start has no policy context, and is refused for that.
            if (unjudged.isEmpty() || records.first().event !is TaskStarted) return emptyList()
            val gate = gate(assembly)
            val calls = records.mapNotNull { (it.event as? ToolCallRecorded)?.call }.associateBy { it.id }
            return if (gate == null) {
                listOf(NO_GATE)
            } else {
                unjudged
                    .filter { read ->
                        val call =
                            calls[read.callId]
                                ?: ToolCall(
                                    read.callId ?: NO_CALL,
                                    task,
                                    session,
                                    SCREEN_JUDGMENT_TOOL,
                                    JsonObject(emptyMap()),
                                    "read for no call",
                                )
                        val before = records.takeWhile { it.seq <= read.seq }
                        gate.judge(call, read.screen, before) is ScreenJudgment.Withheld
                    }.map { "seq ${it.seq}: $GATED" }
            }
        }

        /** The runtime's screen judgment with the policy of [assembly], or `null` when it makes none. */
        @Suppress("SwallowedException") // The message quotes live.json; the refusal says what failed.
        private fun gate(assembly: Assembly): ScreenGate? {
            val rules =
                try {
                    PolicyRules(assembly.ownPackages, assembly.ownLabels, PolicyPins.tuning(assembly.tuning))
                } catch (invalid: IllegalArgumentException) {
                    return null
                }
            return ScreenGate(rules.resolver, rules.engine)
        }

        /**
         * The requests of [records] that got nothing back and of which the log cannot tell
         * whether they were sent. An attempt writes `request/header` (when it changed) and flushes
         * before it calls the model, and a request that got nothing back writes nothing: a stop in
         * the flush and a stop while the model holds the request leave the same log. Within a
         * step, an attempt starts at `step/start`, at a taken steer (`user/message`) and at
         * `request/retry`, and its outcome is an `assistant/message` or `assistant/attempt` with
         * its number (an interrupted prefix is one). Refused at its seq, with one fixed reason:
         * - a step that ends (`step/end`, as a stop or a crash's repair writes it) while its last
         *   attempt has no outcome, and a log that ends so;
         * - an outcome whose attempt is above the step's previous one plus 1: a steer cut the
         *   attempt between off before anything came back, and the log holds nothing of it;
         * - an outcome of an attempt that has one already, or of an earlier attempt: the runtime
         *   writes one per attempt, but for a failure after its own interrupted prefix;
         * - the failure of an attempt with records between it and its interrupted prefix (the
         *   runtime appends the two one after the other, and the intake may write in between): the
         *   log is valid, but replay's request assembly takes the failure only right after its
         *   prefix, and would make a request more;
         * - runtime context (`user/message` RUNTIME_CONTEXT) after an attempt of the open step, as a
         *   `requestError` hook may append it: replay's request assembly pairs what follows an
         *   attempt with the next one, and does not take this shape.
         *
         * A stop once the attempt has a non-empty text prefix the log can hold is not refused: the
         * stop writes that prefix, as an interrupted `assistant/message` (a delta of another kind,
         * or of empty text, leaves none). The phone would have to log the send itself to tell the
         * others apart, a change to the log's format.
         */
        private fun unplaced(records: List<SessionRecord>): List<String> {
            val refused = mutableListOf<String>()
            var open = false
            var pending = false
            var attempts = 0
            var previous: SessionEvent? = null
            var prefix: AssistantMessage? = null
            for (record in records) {
                val event = record.event
                val attempt = (event as? AssistantMessage)?.attempt ?: (event as? AssistantAttempt)?.attempt
                when {
                    event is StepStarted -> {
                        open = true
                        pending = true
                        attempts = 0
                        prefix = null
                    }

                    open && attempts > 0 && isRuntimeContext(event) -> {
                        refused += "seq ${record.seq}: runtime context after an attempt of the step: a log shape " +
                            "beyond what replay's request assembly supports"
                    }

                    event is UserMessage || event is RequestRetry -> {
                        pending = true
                    }

                    attempt != null -> {
                        val afterPrefix = failedAfterPrefix(prefix, event, attempt)
                        refused += outcomeRefusals(record.seq, attempt, attempts, afterPrefix, previous === prefix)
                        attempts = maxOf(attempts, attempt)
                        pending = false
                        prefix = interruptedPrefix(event)
                    }

                    event is StepEnded -> {
                        if (pending) {
                            refused += "seq ${record.seq}: the step ended before its last request got anything back; " +
                                UNPLACED
                        }
                        open = false
                        pending = false
                    }
                }
                previous = event
            }
            if (open && pending) {
                refused += "seq ${records.last().seq}: the log ends before the step's last request got anything " +
                    "back; $UNPLACED"
            }
            return refused
        }

        private fun isRuntimeContext(event: SessionEvent): Boolean =
            event is UserMessage && event.kind == UserMessageKind.RUNTIME_CONTEXT

        /**
         * Why an outcome of [attempt], at [seq], is refused after the step's outcomes up to attempt
         * [attempts]: it skips an attempt, or it is a second outcome of one ([afterPrefix]: but for
         * the failure of the attempt whose interrupted prefix was the step's last outcome, which is
         * refused only when other records came between the two, unless [adjacent]). The reasons
         * name [seq], which the log reader checked, and not [attempt], the input's number.
         */
        private fun outcomeRefusals(
            seq: Long,
            attempt: Int,
            attempts: Int,
            afterPrefix: Boolean,
            adjacent: Boolean,
        ): List<String> {
            val skipped =
                "seq $seq: an attempt of the step after one that got nothing back: a steer cut that one off before " +
                    "anything came back; $UNPLACED"
            val twice =
                "seq $seq: a second outcome of an attempt of the step: the runtime writes one per attempt, a failure " +
                    "after its own prefix aside"
            val between =
                "seq $seq: the failure of an attempt of the step, with records between it and its interrupted " +
                    "prefix: $BETWEEN"
            return listOfNotNull(
                skipped.takeIf { attempt > attempts + 1 },
                twice.takeIf { attempt <= attempts && !afterPrefix },
                between.takeIf { afterPrefix && !adjacent },
            )
        }

        /** Whether [event] fails [attempt], whose interrupted prefix [prefix] was the step's last outcome. */
        private fun failedAfterPrefix(
            prefix: AssistantMessage?,
            event: SessionEvent,
            attempt: Int,
        ): Boolean = event is AssistantAttempt && prefix?.attempt == attempt

        /** [event] when it is an interrupted prefix, the outcome a failure of its attempt may follow. */
        private fun interruptedPrefix(event: SessionEvent): AssistantMessage? =
            (event as? AssistantMessage)?.takeIf { it.interrupted }

        /**
         * Why [records] end where the runtime stopped writing, at the last seq: inside a turn,
         * after `turn/end(STOPPED)` without its `task/stopped`, or between turns after the inbox
         * cleared (only a stop clears it there) without its `task/stopped`. A crash leaves such a
         * log, and so does a stop that ran past its deadline; replay cannot end a run there.
         */
        private fun unfinished(records: List<SessionRecord>): List<String> {
            val last = records.lastOrNull() ?: return emptyList()
            val boundary = records.indexOfLast { it.event is TurnStarted || it.event is TurnEnded }
            val turn = records.getOrNull(boundary)?.event
            val cleared = records.drop(boundary + 1).any { (it.event as? InboxSpliced)?.clears() == true }
            return listOfNotNull(
                "seq ${last.seq}: the log ends inside a turn: $UNFINISHED".takeIf { turn is TurnStarted },
                "seq ${last.seq}: turn/end (STOPPED) is not followed by task/stopped: $UNFINISHED"
                    .takeIf { (last.event as? TurnEnded)?.reason == TurnEndReason.STOPPED },
                "seq ${last.seq}: the inbox cleared between turns is not followed by task/stopped: $UNFINISHED"
                    .takeIf { turn !is TurnStarted && cleared && last.event !is TaskStopped },
            )
        }

        /** Whether this splice only removes entries, as a stop's clear (and a step's take) does. */
        private fun InboxSpliced.clears(): Boolean = added.isEmpty() && removed > 0

        /**
         * The stops of [records] that came while a steer was cutting a request off, before the
         * runtime took it, at the `task/stopped`: the steer's `inbox/spliced` came while an attempt
         * waited for its outcome, and no `user/message` took it before the stop cleared it. The
         * runtime goes from a steer's cut to taking it without waiting for anything, and replay
         * gives a stop only where the runtime waits: it cannot put the stop back there.
         *
         * After `request/retry` the runtime waits out the backoff, then sends the retry, with no
         * record between when the header did not change: a steer there cuts a request only when an
         * interrupted reply of the retry follows it. A stop after a steer in the backoff is not one
         * of these: [unplaced] refuses it, the retry having no outcome. When the stop's clear of the
         * steer comes before that reply, the stop's shutdown wrote it (it clears the inbox, then
         * closes the turn): the retry was out, but whether the steer or the stop cut it off the log
         * does not tell, and the stop is refused as the two together.
         */
        private fun stopsInSteer(records: List<SessionRecord>): List<String> {
            val refused = mutableListOf<String>()
            var waiting = Wait.NO
            var cut = Cut()
            for (record in records) {
                val event = record.event
                if (event is TaskStopped && cut.cutting) {
                    refused += "seq ${record.seq}: " + if (cut.cleared) STOP_WITH_STEER_IN_RETRY else STOP_IN_STEER
                }
                cut = cut.after(event, waiting)
                waiting = waits(event, waiting)
            }
            return refused
        }

        /** Whether an attempt waits for its outcome: no, yes, or the backoff of a retry or the retry. */
        private enum class Wait { NO, YES, RETRY }

        /**
         * A steer's cut as [stopsInSteer] follows it: [cutting] a request, or [inRetry], a steer after
         * `request/retry` that cuts the retry only once an interrupted reply of it follows; [cleared],
         * a clear of the inbox came in [inRetry], before that reply.
         */
        private data class Cut(
            val cutting: Boolean = false,
            val inRetry: Boolean = false,
            val cleared: Boolean = false,
        )

        /** This cut after [event], given whether an attempt waited for its outcome before it. */
        private fun Cut.after(
            event: SessionEvent,
            waiting: Wait,
        ): Cut {
            if (event is InboxSpliced && event.added.any { it.kind == InboxEntryKind.STEER }) {
                return copy(cutting = cutting || waiting == Wait.YES, inRetry = inRetry || waiting == Wait.RETRY)
            }
            val sent = inRetry && event is AssistantMessage && event.interrupted
            val goesOn = cutGoesOn(event)
            val clearedFirst = cleared || clearsInRetry(event)
            return Cut((cutting || sent) && goesOn, inRetry && !sent && goesOn, clearedFirst && goesOn)
        }

        /** Whether [event] clears the inbox while this cut waits for the retry's interrupted reply. */
        private fun Cut.clearsInRetry(event: SessionEvent): Boolean = inRetry && event is InboxSpliced && event.clears()

        /**
         * Whether a steer's cut goes on past [event]: not once a `user/message` took the steer, a
         * reply came in full (its steer waits for the step's end), the attempt failed or the task
         * stopped.
         */
        private fun cutGoesOn(event: SessionEvent): Boolean =
            when {
                event is UserMessage -> event.kind != UserMessageKind.USER
                event is AssistantMessage -> event.interrupted
                else -> event !is AssistantAttempt && event !is TaskStopped
            }

        /** Whether an attempt waits for its outcome after [event], given whether one did before. */
        private fun waits(
            event: SessionEvent,
            waiting: Wait,
        ): Wait =
            when {
                event is StepStarted -> Wait.YES
                event is RequestRetry -> Wait.RETRY
                event is UserMessage -> if (event.kind == UserMessageKind.USER) Wait.YES else waiting
                event is AssistantMessage || event is AssistantAttempt || event is StepEnded -> Wait.NO
                else -> waiting
            }

        private fun condition(event: ToolCallRecorded): String? =
            (event.call.args["condition"] as? JsonPrimitive)?.content

        private fun refOf(header: RequestHeader): ModelRef = ModelRef(header.provider, header.model, header.protocol)

        private fun read(
            dir: Path,
            name: String,
            secrets: List<String>,
            build: LiveBuild?,
            unclassified: List<String>,
        ): LiveLogSource {
            require(
                dir.isDirectory(NOFOLLOW_LINKS),
            ) { "the import directory is not a directory (a link or another type)" }
            val stray =
                readable("the import directory") {
                    Files.list(dir).use { files ->
                        files
                            .map { it.name }
                            .filter { it !in KNOWN }
                            .sorted()
                            .toList()
                    }
                }
            require(stray.isEmpty()) {
                "stray entries: ${stray.size} (an import directory holds ${KNOWN.joinToString()} only)"
            }
            requireTypes(dir)
            val manifestBytes = readable(MANIFEST) { dir.resolve(MANIFEST).readBytes() }
            val manifestText = utf8(manifestBytes)
            val bytes = readable(ReplayFiles.SESSION) { dir.resolve(ReplayFiles.SESSION).readBytes() }
            val raw = bytes.decodeToString()
            val blobFiles = blobFiles(dir)
            requireNoKeys(mapOf(MANIFEST to manifestText, ReplayFiles.SESSION to raw), blobFiles, secrets)
            val manifest = manifest(manifestBytes, manifestText)
            val log = log(bytes)
            requireCanonical(raw, log)
            val records = log.records
            val authored = AuthoredScenarios.ALL.map { it.name }
            val refused =
                manifestRefusals(manifest, records) +
                    LiveBuild.refusals(manifest.commit, build) +
                    refusals(records, manifest.assembly, log.header.taskId, log.header.sessionId) +
                    unclassified.map { "$it has no class in normalized-fields.txt (add it there)" } +
                    listOfNotNull("the name is an authored fixture's name".takeIf { name in authored })
            require(refused.isEmpty()) { refused.joinToString("; ") }
            val started =
                requireNotNull(records.first().event as? TaskStarted) { "the log does not start with task/start" }
            val requests = requests(records)
            val ref = refOf(records.firstNotNullOf { it.event as? RequestHeader })
            return LiveLogSource(
                name = name,
                description = manifest.description,
                commit = manifest.commit,
                info = ModelInfo(ref.provider, ref.model, ref.protocol, manifest.capabilities),
                task = ScenarioTask(started.level, started.unattended),
                assembly = manifest.assembly,
                device = manifest.device,
                secrets = secrets,
                stimuli = LiveDiagnostics.script(USER_SIDE) { UserScript.of(records) },
                expected =
                    LiveDiagnostics.script("the log does not normalize") {
                        FixtureTexts.normalized(log, emptyList(), secrets = secrets).session
                    },
                requests = requests,
                script = LiveDiagnostics.script(MODEL_SIDE) { ModelScript.of(records, requests) },
                steps = LiveDiagnostics.script(DEVICE_SIDE) { DeviceScript.of(records, ReplayOverride()) },
                blobs = blobs(blobFiles, references(raw, records)),
            )
        }

        /**
         * [read] of [place] (a fixed name: a file of the import directory, or a blob by number),
         * refused naming [place] only when it throws an [IOException], whose message is the path.
         */
        private fun <T> readable(
            place: String,
            read: () -> T,
        ): T =
            try {
                read()
            } catch (unreadable: IOException) {
                throw IllegalArgumentException("$place cannot be read", unreadable)
            } catch (unreadable: UncheckedIOException) {
                // A directory's listing that failed while it was read.
                throw IllegalArgumentException("$place cannot be read", unreadable)
            }

        /** The files of `blobs/` in [dir] by name, in name order; none when there is no `blobs/`. */
        private fun blobFiles(dir: Path): List<Pair<String, ByteArray>> {
            val blobs = dir.resolve(ReplayFiles.BLOBS)
            if (!blobs.exists(NOFOLLOW_LINKS)) return emptyList()
            val files = readable("${ReplayFiles.BLOBS}/") { Files.list(blobs).use { it.toList() } }.sortedBy { it.name }
            return files.mapIndexed { i, file ->
                file.name to readable("${ReplayFiles.BLOBS}/ entry ${i + 1}") { file.readBytes() }
            }
        }

        /**
         * Refuses [dir] unless `live.json` and `session.jsonl` are regular files and `blobs/`, if
         * there, is a directory of regular files named as blobs ([ReplayFiles.BLOB_NAME]). Links
         * are refused, not followed: what is imported is what the directory holds. The entries at
         * fault are counted, not named.
         */
        private fun requireTypes(dir: Path) {
            for (file in listOf(MANIFEST, ReplayFiles.SESSION)) {
                val path = dir.resolve(file)
                require(path.exists(NOFOLLOW_LINKS)) { "$file is missing" }
                require(path.isRegularFile(NOFOLLOW_LINKS)) { "$file is not a regular file (a link or another type)" }
            }
            val blobs = dir.resolve(ReplayFiles.BLOBS)
            if (!blobs.exists(NOFOLLOW_LINKS)) return
            require(blobs.isDirectory(NOFOLLOW_LINKS)) {
                "${ReplayFiles.BLOBS} is not a directory (a link or another type)"
            }
            val odd =
                readable("${ReplayFiles.BLOBS}/") {
                    Files.list(blobs).use { entries ->
                        entries
                            .filter {
                                !it.isRegularFile(
                                    NOFOLLOW_LINKS,
                                ) || !ReplayFiles.BLOB_NAME.matches(it.name)
                            }.count()
                    }
                }
            require(odd == 0L) {
                "${ReplayFiles.BLOBS} holds entries that are not blob files " +
                    "(regular files named by their SHA-256): $odd"
            }
        }

        /**
         * Refuses [texts] (by file name) and [blobs] (by number, from 1 in name order) when one of
         * [secrets] is in one of them: a key in the phone's log is never imported, not even
         * redacted. Counted as [Credentials.redact] finds them in text and [Credentials.hits] in
         * bytes; the message gives the placeholders.
         */
        private fun requireNoKeys(
            texts: Map<String, String>,
            blobs: List<Pair<String, ByteArray>>,
            secrets: List<String>,
        ) {
            val hits =
                texts.map { (file, text) -> file to Credentials.redact(text, secrets).hits } +
                    blobs.mapIndexed { i, (_, bytes) ->
                        "${ReplayFiles.BLOBS}/ entry ${i + 1}" to
                            Credentials.hits(bytes, secrets)
                    }
            val found =
                hits.mapNotNull { (place, inPlace) ->
                    val counts =
                        inPlace.toSortedMap().entries.joinToString { (n, times) ->
                            "${Credentials.placeholder(n)} $times time(s)"
                        }
                    "$place: $counts".takeIf { inPlace.isNotEmpty() }
                }
            require(found.isEmpty()) {
                "keys of the run are in ${found.joinToString("; ")}; find out how they got there"
            }
        }

        /** [text], decoded from [bytes], as a [LiveManifest]; refused unless [requireEncoded] holds too. */
        private fun manifest(
            bytes: ByteArray,
            text: String,
        ): LiveManifest {
            val manifest =
                try {
                    LiveManifest.decode(text)
                } catch (invalid: IllegalArgumentException) {
                    // SerializationException (unknown or missing key, bad value) and failed `require`s
                    // alike; their messages quote the input, so the reason is worked out again.
                    throw IllegalArgumentException(LiveDiagnostics.manifest(text), invalid)
                }
            requireEncoded(bytes, text, manifest)
            return manifest
        }

        /**
         * [bytes] of `live.json` decoded as UTF-8, strictly: bytes that are not UTF-8 are refused
         * where they start, by line and column, never replaced (a replaced byte would read as the
         * U+FFFD that the encoder writes back).
         */
        private fun utf8(bytes: ByteArray): String {
            val decoder =
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            // UTF-8 never decodes to more chars than it has bytes.
            val chars = CharBuffer.allocate(bytes.size)
            val result = decoder.decode(ByteBuffer.wrap(bytes), chars, true)
            val decoded = chars.flip().toString()
            require(!result.isError) { "$MANIFEST is not UTF-8, at ${lineAndColumn(decoded)}" }
            return decoded
        }

        /**
         * Refuses [bytes], decoded as [text], unless they are [manifest] as [LiveManifest.encode]
         * writes it, byte for byte. Only where it first differs is named, by line and column.
         */
        private fun requireEncoded(
            bytes: ByteArray,
            text: String,
            manifest: LiveManifest,
        ) {
            val written = LiveManifest.encode(manifest)
            if (written.encodeToByteArray().contentEquals(bytes)) return
            val at = text.indices.firstOrNull { it >= written.length || text[it] != written[it] } ?: text.length
            val where = lineAndColumn(text.substring(0, at))
            throw IllegalArgumentException("$MANIFEST is not as this build writes it (LiveManifest.encode), at $where")
        }

        /** Where the text after [before] starts: its line and column, from 1. */
        private fun lineAndColumn(before: String): String =
            "line ${before.count { it == '\n' } + 1}, column ${before.length - before.lastIndexOf('\n')}"

        /**
         * Why [manifest] is refused: a held-out task, mode A, a real device, and an assembly that is
         * not the one the phone ran [records] with ([LiveAssembly.unbound]).
         */
        private fun manifestRefusals(
            manifest: LiveManifest,
            records: List<SessionRecord>,
        ): List<String> =
            listOfNotNull(
                "pool heldout: held-out tasks stay out of CI, where prompts are tuned"
                    .takeIf { manifest.pool == LivePool.HELDOUT },
                "mode A: the phone ran a computer's task, which replay has no assembly for"
                    .takeIf { manifest.mode == LiveMode.A },
                "a real device: its screens may show the owner's data; record on an emulator"
                    .takeIf { !manifest.emulator },
            ) + LiveAssembly.unbound(records, manifest.assembly)

        private fun log(bytes: ByteArray): SessionLog {
            val log =
                try {
                    SessionCodec().read(bytes)
                } catch (unreadable: SessionLogException) {
                    // Corrupt, an unknown type that is not ignorable, or another format version; the
                    // message quotes the line, so only its position is kept.
                    throw IllegalArgumentException(LiveDiagnostics.log(unreadable), unreadable)
                }
            require(log.skipped.isEmpty()) {
                "${ReplayFiles.SESSION}: records of unknown types ${log.skipped.map { it.seq }}"
            }
            require(log.truncatedTail == null) { "${ReplayFiles.SESSION}: the last line is torn" }
            return log
        }

        /**
         * Refuses a [raw] log that is not [log] as this build writes it ([FixtureTexts.canonical]):
         * another format version, or a line written otherwise. Only the first line that differs is
         * named, and whether a value or only the layout differs.
         */
        private fun requireCanonical(
            raw: String,
            log: SessionLog,
        ) {
            val written = FixtureTexts.canonical(log)
            if (written == raw) return
            val (want, got) = written.split('\n') to raw.split('\n')
            val at = (0..maxOf(want.size, got.size)).first { want.getOrNull(it) != got.getOrNull(it) }
            val (a, b) = want.getOrNull(at)?.let(::parsed) to got.getOrNull(at)?.let(::parsed)
            val line = a?.let { FixtureTexts.recordLine(at, it) } ?: "line ${at + 1}"
            val where =
                when {
                    a == null || b == null -> "its text"
                    a == b -> "its layout"
                    else -> "a value"
                }
            throw IllegalArgumentException(
                "${ReplayFiles.SESSION} is not as this build writes it, at $line, $where (another build or version)",
            )
        }

        @Suppress("SwallowedException") // Its message would quote the line; the line is named by its number instead.
        private fun parsed(line: String): JsonElement? =
            try {
                Normalizer.parse(line)
            } catch (notJson: IllegalArgumentException) {
                // SerializationException: the line differs in its text, not in a value.
                null
            }

        /**
         * The requests of the log, as [ModelScript] reads its outcomes: one for each outcome
         * (`assistant/message`, `assistant/attempt`; an interrupted message and the attempt right
         * after it are one failed request), sent right before it with the latest `request/header`.
         * The log does not hold a request's messages, so these have none: replay reads only the
         * settings ([ReplayChatModel.prepare]). A request that got nothing back has no outcome and
         * no place here; [refusals] refuses the logs that may hold one ([unplaced]).
         */
        private fun requests(records: List<SessionRecord>): List<RecordedRequest> {
            val sent = mutableListOf<RecordedRequest>()
            var header: RequestHeader? = null
            records.forEachIndexed { index, record ->
                val event = record.event
                val before = records.getOrNull(index - 1)?.event
                if (event is RequestHeader) header = event
                val failedAfterPrefix = event is AssistantAttempt && before is AssistantMessage && before.interrupted
                if ((event is AssistantMessage || event is AssistantAttempt) && !failedAfterPrefix) {
                    sent += request(sent.size + 1, record.seq - 1, header)
                }
            }
            return sent
        }

        private fun request(
            n: Int,
            logSeq: Long,
            header: RequestHeader?,
        ): RecordedRequest {
            requireNotNull(header) { "seq ${logSeq + 1}: a reply before any request/header" }
            return RecordedRequest(n, logSeq, refOf(header), header.toRequest(emptyList()))
        }
    }
}

private const val BLOB = "blob"
private const val MIME = "mime"

/** The first bytes of a PNG, a JPEG, and a WebP's RIFF container and its form type (at [RIFF_HEADER]). */
private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
private val RIFF = "RIFF".toByteArray()
private val WEBP = "WEBP".toByteArray()
private const val RIFF_HEADER = 8

/** The objects of [records] ([raw], their lines) that name a blob, each with its record's seq. */
private fun references(
    raw: String,
    records: List<SessionRecord>,
): List<Pair<Long, JsonObject>> =
    records.zip(raw.split('\n').drop(1)).flatMap { (record, line) ->
        blobObjects(Json.parseToJsonElement(line)).map { record.seq to it }
    }

/**
 * [files] (`blobs/`, by name in name order) by reference, checked against the log's
 * [references] to them: each content matches its name; together they are exactly the
 * blobs referenced; each is the image the log says it is ([requireImages]). Refused
 * counted, and named by the first seq that references one, never by a blob's name.
 */
private fun blobs(
    files: List<Pair<String, ByteArray>>,
    references: List<Pair<Long, JsonObject>>,
): Map<BlobRef, ByteArray> {
    val referenced = linkedMapOf<String, Long>()
    for ((seq, named) in references) referenced.putIfAbsent(named.getValue(BLOB).jsonPrimitive.content, seq)
    val names = files.map { it.first }.toSet()
    val mismatched = files.count { (name, bytes) -> ReplayFiles.sha256(bytes) != name }
    val missing = referenced.filterKeys { it !in names }.values
    val unused = names.count { it !in referenced }
    val problems =
        buildList {
            if (mismatched >
                0
            ) {
                add(
                    "${ReplayFiles.BLOBS}/ holds entries whose content does not match their name: $mismatched",
                )
            }
            if (missing.isNotEmpty()) {
                add(
                    "the log references blobs that ${ReplayFiles.BLOBS}/ does not hold: ${missing.size}, " +
                        "the first at seq ${missing.min()}",
                )
            }
            if (unused > 0) add("${ReplayFiles.BLOBS}/ holds entries the log does not reference: $unused")
        }
    require(problems.isEmpty()) { problems.joinToString("; ") }
    val blobs = files.associate { (name, bytes) -> BlobRef(name) to bytes }
    requireImages(references, blobs)
    return blobs
}

/**
 * Refuses [blobs] unless each is the image the log's [references] say it is: every object
 * that names a blob gives an image mime type ([Part.IMAGE_MIMES]) whose signature the blob
 * starts with ([isImage]). A file of another kind (text, say) is not reviewed as a frame.
 * Counted, and named by the first seq that references one.
 */
private fun requireImages(
    references: List<Pair<Long, JsonObject>>,
    blobs: Map<BlobRef, ByteArray>,
) {
    val notImages = linkedMapOf<String, Long>()
    for ((seq, named) in references) {
        val blob = named.getValue(BLOB).jsonPrimitive.content
        val mime = (named[MIME] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val bytes = blobs.getValue(BlobRef(blob))
        if (mime == null || !isImage(mime, bytes)) notImages.putIfAbsent(blob, seq)
    }
    require(notImages.isEmpty()) {
        "blobs that are not the image the log says they are: ${notImages.size}, " +
            "the first referenced at seq ${notImages.values.min()}"
    }
}

/** The objects in [element] that name a blob (a string field `blob` spelled as a blob's name). */
private fun blobObjects(element: JsonElement): List<JsonObject> =
    when (element) {
        is JsonObject -> {
            val blob = (element[BLOB] as? JsonPrimitive)?.takeIf { it.isString }?.content
            listOfNotNull(element.takeIf { blob != null && ReplayFiles.BLOB_NAME.matches(blob) }) +
                element.values.flatMap(::blobObjects)
        }

        is JsonArray -> {
            element.flatMap(::blobObjects)
        }

        is JsonPrimitive -> {
            emptyList()
        }
    }

/** Whether [bytes] start with the signature of [mime], one of [Part.IMAGE_MIMES]. */
private fun isImage(
    mime: String,
    bytes: ByteArray,
): Boolean =
    when (mime) {
        "image/png" -> bytes.startsWith(PNG_SIGNATURE)
        "image/jpeg" -> bytes.startsWith(JPEG_SIGNATURE)
        "image/webp" -> bytes.startsWith(RIFF) && bytes.drop(RIFF_HEADER).startsWith(WEBP)
        else -> false
    }

private fun ByteArray.startsWith(prefix: ByteArray): Boolean = toList().startsWith(prefix)

private fun List<Byte>.startsWith(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
