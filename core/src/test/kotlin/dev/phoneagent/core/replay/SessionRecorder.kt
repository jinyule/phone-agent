@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.BlobRef
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ChatRequest
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.ModelInfo
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.TaskStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/**
 * Where record mode gets a session from: the model, the device and the user of one scenario, and
 * what `scenario.json` says about them. Two kinds: the authored scenarios on the JVM
 * ([AuthoredScenario]), and a session a real model ran on an emulator, imported from the phone's
 * log ([LiveLogSource]).
 */
interface RecordingSource {
    /** The fixture directory's name. */
    val name: String

    /** How the session is produced. */
    val recording: Recording

    /** What the scenario shows, for reviewers. */
    val description: String

    /**
     * The commit of the build that ran the session, for reviewers ([Scenario.commit]), `null`
     * when it is this one (an authored script).
     */
    val commit: String? get() = null

    /** The main model, as `scenario.json` keeps it. */
    val info: ModelInfo

    /** The task's start settings. */
    val task: ScenarioTask

    /** Product settings that differ from the defaults. */
    val assembly: Assembly

    /** The device side that is not in the log. */
    val device: Device

    /** Keys the session used; each becomes `{{credential:n}}` (N5). */
    val secrets: List<String>

    /** What the user and the app do, in order. */
    val stimuli: List<Stimulus>

    /**
     * The normalized `session.jsonl` the recording must come out as, or `null` when nothing says
     * so beforehand (an authored script). An imported log gives its own: a recording that differs
     * from it is not installed ([SessionRecorder.record]).
     */
    val expected: String? get() = null

    /** A fresh model for one recording. */
    fun model(): ChatModel

    /**
     * A fresh device for one recording, for a device that analyzes its snapshots with [analyzer]
     * (the product's) and answers per tool call, the one [currentCall] says is being executed
     * ([OpenCall] over the recorded log).
     */
    fun screen(
        analyzer: SnapshotAnalyzer,
        currentCall: suspend () -> ToolCallId?,
    ): ScreenPort
}

/**
 * The model of a recording: [model]'s replies with their `{{fromRequest:…}}` templates resolved
 * against each request, as [ReplayChatModel] resolves them; [templates] puts them back into the
 * fixture (N7).
 */
class TemplatingModel(
    private val model: ChatModel,
) : ChatModel by model {
    private val resolved = mutableMapOf<ToolCallId, RequestTemplates.Resolved>()

    /** What each reply's templates resolved to, by call. */
    val templates: Map<ToolCallId, RequestTemplates.Resolved> get() = resolved

    override suspend fun complete(
        request: ChatRequest,
        onDelta: (Delta) -> Unit,
    ): ChatResponse {
        val reply = model.complete(request, onDelta)
        val live = RequestTemplates.resolve(reply, request, "the reply to request #${resolved.size + 1}")
        resolved += RequestTemplates.changes(reply, live)
        return live
    }
}

/**
 * The device of a recording: forwards to [port] and keeps what the log will not hold
 * (`replay.override.json`, [DeviceFact]): an `awaitChange`'s result, a `frame` that gave none,
 * a read, frame or wait that threw or was cut off, the message of an action that threw, and how
 * long each port call took in virtual time ([now]). Calls are counted per tool call as
 * [DeviceScript] counts them, the call being the one the log says is open ([currentCall]); a
 * capture counts whether or not the runtime keeps its frame, as [DeviceScript] reads each capture
 * off the judgment that allowed it.
 * Snapshots and outcomes come back analyzed by [analyzer], as a real port gives them.
 *
 * A port call replay could not give again fails loudly: an exception of a class [ThrownTypes]
 * cannot rebuild, a frame of a mime type the log does not keep.
 */
class FactRecorder(
    private val port: ScreenPort,
    private val analyzer: SnapshotAnalyzer,
    private val currentCall: suspend () -> ToolCallId?,
    private val now: () -> Long,
) : ScreenPort {
    private val ops = mutableMapOf<ToolCallId?, Int>()
    private val kept = mutableListOf<DeviceFact>()

    override val surface: SurfaceRef get() = port.surface

    /** The facts so far, with the calls' ids as the log has them. */
    val facts: List<DeviceFact> get() = kept.toList()

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot =
        call(DevicePort.SNAPSHOT) { analyzer.analyzed(port.snapshot(options)) }

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome =
        call(DevicePort.ACT) {
            // The read is analyzed as a real port analyzes every snapshot it registers.
            val analyzed =
                object : ActionCheck {
                    override suspend fun proceed(read: ScreenSnapshot): Boolean = check.proceed(analyzer.analyzed(read))

                    override suspend fun proceed(
                        read: ScreenSnapshot,
                        match: TouchMatch,
                    ): Boolean = check.proceed(analyzer.analyzed(read), match)
                }
            analyzer.analyzed(port.act(action, on, judged, analyzed))
        }

    /**
     * Not counted as a port call nor kept as a fact: replay gives the answer again from the log
     * ([staleBeforeCards]).
     */
    override suspend fun staleBeforeCheck(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
    ): ActionOutcome.StaleReason? = port.staleBeforeCheck(action, on, judged)

    override suspend fun launch(target: LaunchTarget): ActionOutcome =
        call(DevicePort.LAUNCH) { analyzer.analyzed(port.launch(target)) }

    override suspend fun frame(
        maxEdge: Int,
        som: Boolean,
    ): Frame? =
        call(DevicePort.FRAME, { it == null }) {
            port.frame(maxEdge, som)?.also { frame ->
                check(frame.mime in Part.IMAGE_MIMES) {
                    "a frame of ${frame.mime} is not logged, so replay cannot give it again"
                }
            }
        }

    override suspend fun awaitChange(timeoutMs: Long): Boolean =
        call(DevicePort.AWAIT_CHANGE, changed = { it }) { port.awaitChange(timeoutMs) }

    @Suppress("TooGenericExceptionCaught") // Whatever the device threw, replay must throw it again.
    private suspend fun <T> call(
        kind: DevicePort,
        noFrame: (T) -> Boolean = { false },
        changed: (T) -> Boolean? = { null },
        block: suspend () -> T,
    ): T {
        val call = currentCall()
        val op = (ops[call] ?: 0) + 1
        ops[call] = op
        val start = now()
        val moves = kind == DevicePort.ACT || kind == DevicePort.LAUNCH
        var ended = false
        val result =
            try {
                block().also { ended = true }
            } catch (cut: CancellationException) {
                throw cut
            } catch (failure: Exception) {
                ended = true
                val thrown = Thrown(failure.javaClass.name, failure.message.orEmpty())
                keep(DeviceFact(call?.value, op, kind, throws = thrown, delayMs = now() - start))
                throw failure
            } finally {
                // Cut off (or an Error, which fails the recording anyway): an action is logged as
                // not finished; a read, frame or wait is not logged, so it is kept as a hang.
                if (!ended && !moves) keep(DeviceFact(call?.value, op, kind, hangs = true, delayMs = now() - start))
            }
        val delay = now() - start
        val (answer, none) = changed(result) to noFrame(result)
        if (answer != null || none || delay > 0) {
            keep(DeviceFact(call?.value, op, kind, changed = answer, noFrame = none, delayMs = delay))
        }
        return result
    }

    private fun keep(fact: DeviceFact) {
        kept += fact
    }
}

/**
 * Record mode: runs a [RecordingSource] through the product loop, then writes it as a fixture:
 * normalized (N1–N5), templates put back (N7), the device facts the log lacks, the blobs, the
 * sidecars and the current policy pin. The fixture is staged outside the sources and scanned there
 * with gitleaks; only then is it installed, and the privacy checklist ([PrivacyChecklist]) is
 * written next to the staged copy. A fixture is only committed after a person went through that
 * list. A live source is held to two more rules: its recording must be the session it says it is
 * ([RecordingSource.expected]), and none of its keys may be anywhere in the fixture.
 */
object SessionRecorder {
    /** The staged fixture's directory under `<work>/<name>/`. */
    const val STAGED: String = "fixture"

    /** How every refusal of a live recording starts. */
    const val NOT_RECORDED: String = "not recorded, the fixture directory untouched"

    /**
     * Records [source] in [scope]'s virtual time and installs it as the fixture in [dir], replacing
     * its fixture files. The fixture is first written to `<work>/<name>/fixture/` ([STAGED]; [work]
     * is under `build/`, never committed) and scanned there with [gitleaks] (`null`: not installed);
     * its checklist goes to `<work>/<name>/privacy-checklist.md`. [dir] is touched only when the
     * scan is clean, or when gitleaks is not installed and the source is authored with no keys
     * (a warning on stderr); the staged copy is left for review either way.
     *
     * Fails with [AssertionError] when the run did not use up its stimuli or failed, and with
     * [IllegalStateException], [dir] untouched, when gitleaks found something, failed itself, or
     * is not installed for a live source or one with keys; for a live source also when one of its
     * keys had to be replaced by `{{credential:n}}` anywhere in the session or the requests, when
     * one is in a file of the staged fixture (`blobs/` too), and when the normalized
     * `session.jsonl` is not [RecordingSource.expected] line for line (the first difference is
     * named). Keys are found in
     * the three spellings of [Credentials.redact] only (as written, or JSON-escaped once or twice),
     * not in another case or split across values; the bytes of `blobs/` are scanned for them too,
     * and the pictures of its frames are reviewed by hand with the privacy checklist.
     *
     * For a live source every failure is [NOT_RECORDED] and a reason made of three things only
     * ([LiveDiagnostics]): a fixed reason, a place record mode found itself (a stimulus by its
     * kind, number and the seq it is given after, [StimulusFailure.withoutContent]; a record of
     * the session by its seq and type; a file of the staged fixture by its name, a blob by its
     * number) and counts (gitleaks' findings, a key's hits by its placeholder). What escaped the
     * loop or failed otherwise is named by its class only. Never the input, a tool's output,
     * anything of an exception's message or cause, the source's name or a directory: the staged
     * fixture is under `<work>/<name>/`. An authored source's failures say everything.
     */
    suspend fun record(
        scope: TestScope,
        source: RecordingSource,
        dir: Path,
        work: Path,
        gitleaks: Path? = Gitleaks.onPath(),
    ) {
        if (source.recording != Recording.LIVE) return recorded(scope, source, dir, work, gitleaks)
        try {
            recorded(scope, source, dir, work, gitleaks)
        } catch (cut: CancellationException) {
            throw cut
        } catch (failed: AssertionError) {
            // Said again without its content or cause, which may quote the phone's log.
            throw AssertionError(refusal(failed))
        } catch (failed: Exception) {
            // As above; an exception of any class may quote the log, a file or a tool.
            error(refusal(failed))
        }
    }

    /**
     * Why a live recording failed with [failed]: its own reason when record mode refused it
     * ([Refused], built from places, counts and fixed reasons), the stimulus without its content,
     * else the class of [failed] only.
     */
    private fun refusal(failed: Throwable): String {
        val reason =
            when (failed) {
                is Refused -> failed.message.orEmpty()
                is StimulusFailure -> failed.withoutContent
                else -> "the recording failed: ${failed.javaClass.simpleName}"
            }
        return "$NOT_RECORDED: $reason"
    }

    /** A refusal of record mode that names places, counts and fixed reasons only. */
    private sealed interface Refused

    /** [Refused] of the run, an [AssertionError] as the run's failures are. */
    private class RunRefused(
        message: String,
    ) : AssertionError(message),
        Refused

    /** [Refused] by a check, an [IllegalStateException] as the checks' failures are. */
    private class CheckRefused(
        message: String,
    ) : IllegalStateException(message),
        Refused

    /** Fails with [message] unless [ok]: a [CheckRefused] when [live], else an [IllegalStateException]. */
    private inline fun checkFor(
        live: Boolean,
        ok: Boolean,
        message: () -> String,
    ) {
        if (!ok) throw if (live) CheckRefused(message()) else IllegalStateException(message())
    }

    private suspend fun recorded(
        scope: TestScope,
        source: RecordingSource,
        dir: Path,
        work: Path,
        gitleaks: Path?,
    ) {
        val live = source.recording == Recording.LIVE
        val model = TemplatingModel(source.model())
        val scenario =
            Scenario(
                Scenario.FORMAT,
                source.recording,
                source.description,
                source.info,
                source.task,
                PolicyPins.current(PolicyPins.tuning(source.assembly.tuning)),
                source.assembly,
                source.device,
                commit = source.commit,
            )
        val now = { scope.testScheduler.currentTime }
        val harness =
            ReplayHarness(scope, scenario, model) { analyzer, current ->
                FactRecorder(source.screen(analyzer, current), analyzer, current, now)
            }
        val driver =
            SessionDriver(scope, harness, source.stimuli, TaskStarted(source.task.level, source.task.unattended))
        driver.run()
        checkRan(source, harness.uncaught.firstOrNull(), driver.left)
        val log = harness.log()
        val requests = harness.tape.requests
        val texts = FixtureTexts.normalized(log, requests, model.templates, source.secrets)
        val facts = (harness.screen as FactRecorder).facts
        val override =
            ReplayOverride(
                device =
                    facts.map { fact ->
                        fact.copy(
                            call = fact.call?.let { requireNotNull(texts.normalizer.tokenOf(FieldClass.CALL, it)) },
                        )
                    },
            )
        val staged = work.resolve(source.name).resolve(STAGED)
        FixtureTexts.write(staged, scenario, texts, override, blobs(harness.files, texts))
        val scan = if (live) scanned(staged, gitleaks) else Gitleaks.scan(staged, gitleaks)
        PrivacyChecklist.write(
            work.resolve(source.name),
            PrivacyChecklist.text(source.name, log, scenario, override, scan),
        )
        checkFor(
            live,
            scan !is Gitleaks.Scan.Found,
        ) { found(source, staged, dir, (scan as Gitleaks.Scan.Found).report) }
        val scanOptional = source.recording == Recording.AUTHORED && source.secrets.isEmpty()
        checkFor(live, scan != Gitleaks.Scan.NotInstalled || scanOptional) {
            val recording = "a ${source.recording.name.lowercase()} recording with ${source.secrets.size} key(s)"
            if (live) {
                "gitleaks is not installed; $recording is installed only after a scan"
            } else {
                "${source.name}: gitleaks is not installed; $recording is installed only after a scan, $dir untouched"
            }
        }
        if (live) checkLive(source, texts, staged)
        FixtureTexts.install(staged, dir)
    }

    /**
     * [Gitleaks.scan] of a live source's [staged] fixture; its failure, which quotes gitleaks'
     * output and names [staged], said without them.
     */
    @Suppress("SwallowedException") // gitleaks' output may quote the fixture; the refusal says what failed instead.
    private fun scanned(
        staged: Path,
        gitleaks: Path?,
    ): Gitleaks.Scan =
        try {
            Gitleaks.scan(staged, gitleaks)
        } catch (failed: IllegalStateException) {
            // gitleaks failed itself or did not finish.
            throw CheckRefused("gitleaks failed or did not finish: the staged fixture is not scanned")
        }

    /**
     * Fails unless the run used up its stimuli ([left]) and nothing [escaped] its loop: with
     * everything for an authored source, with the class of what escaped, or the count of stimuli,
     * for a live one ([RunRefused]).
     */
    private fun checkRan(
        source: RecordingSource,
        escaped: Throwable?,
        left: List<Stimulus>,
    ) {
        val live = source.recording == Recording.LIVE
        if (escaped != null) {
            throw if (live) {
                RunRefused("the run failed: ${escaped.javaClass.simpleName} escaped the loop")
            } else {
                AssertionError("${source.name}: escaped the loop", escaped)
            }
        }
        if (left.isNotEmpty()) {
            throw if (live) {
                RunRefused("stimuli never given: ${left.size}")
            } else {
                AssertionError("${source.name}: stimuli never given: $left")
            }
        }
    }

    /**
     * Why gitleaks' [report] on [staged] refuses recording [source]: the report for an authored
     * source; for a live one how many findings, since the report quotes the fixture.
     */
    private fun found(
        source: RecordingSource,
        staged: Path,
        dir: Path,
        report: String,
    ): String =
        if (source.recording == Recording.LIVE) {
            "gitleaks found something in the staged fixture (findings: ${findings(report)}); scan it again to " +
                "see it (its report quotes the fixture)"
        } else {
            "${source.name}: gitleaks found secrets in the staged fixture $staged, $dir untouched:\n$report"
        }

    /** How many findings a gitleaks [report] (`--verbose`) gives: one `RuleID:` line each. */
    private fun findings(report: String): Int = report.lineSequence().count { it.trimStart().startsWith("RuleID:") }

    /**
     * The rules of a live source: no key of [source] had to be replaced in [texts] (a hit means it
     * reached the phone's log, which is never imported, not even redacted); no key is in a file of
     * the [staged] fixture, as [Credentials.redact] spells it (what the normalizer does not read,
     * `scenario.json` among them), the blobs of `blobs/` included ([Credentials.hits]; their
     * frames' pictures are reviewed by hand with the privacy checklist); and [texts]' session is
     * the one [source] expects. The messages give the files, blobs by number (from 1, in name
     * order), placeholders and counts, never a key or a blob's name, and for a difference the
     * record, not its text ([FixtureTexts.firstDifferenceAt]).
     */
    private fun checkLive(
        source: RecordingSource,
        texts: FixtureTexts.Normalized,
        staged: Path,
    ) {
        val hits = texts.normalizer.credentialHits.toSortedMap()
        checkFor(live = true, hits.isEmpty()) {
            "keys of the run are in the recording: ${counts(hits)}; find out how they got into the phone's log"
        }
        val files = Files.list(staged).use { list -> list.filter { it.isRegularFile() }.toList() }
        val blobs = staged.resolve(ReplayFiles.BLOBS)
        val frames = if (blobs.isDirectory()) Files.list(blobs).use { it.toList() } else emptyList()
        val inFiles =
            files.sortedBy { it.name }.map { it.name to Credentials.redact(it.readText(), source.secrets).hits } +
                frames.sortedBy { it.name }.mapIndexed { i, blob ->
                    "${ReplayFiles.BLOBS}/ entry ${i + 1}" to Credentials.hits(blob.readBytes(), source.secrets)
                }
        val found =
            inFiles.mapNotNull { (place, inPlace) ->
                "$place: ${counts(inPlace.toSortedMap())}".takeIf { inPlace.isNotEmpty() }
            }
        checkFor(live = true, found.isEmpty()) {
            "keys of the run are in the staged fixture: ${found.joinToString("; ")}; find out how they got there"
        }
        val expected = source.expected
        checkFor(live = true, expected == null || expected == texts.session) {
            "run again on the JVM, the session is not the one the phone logged (another build on the phone, or " +
                "a device fact the log does not hold): " +
                FixtureTexts.firstDifferenceAt(expected.orEmpty(), texts.session)
        }
    }

    private fun counts(hits: Map<Int, Int>): String =
        hits.entries.joinToString { (n, count) -> "${Credentials.placeholder(n)} $count time(s)" }

    private suspend fun blobs(
        files: SessionFiles,
        texts: FixtureTexts.Normalized,
    ): Map<BlobRef, ByteArray> =
        FixtureTexts.referenced(texts.session, texts.requests).associateWith { ref ->
            requireNotNull(files.blobs.get(ref)) { "blob ${ref.value} is referenced but was never stored" }
        }
}
