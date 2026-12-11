package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.ContextInput
import dev.phoneagent.core.agent.Interceptor
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.Recovery
import dev.phoneagent.core.agent.RequestFailure
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.ReasoningLevel
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.InboxEntry
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.RequestHeader
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.testing.FakeChatModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.seconds

/**
 * The requests a live import reads off the phone's log (WP11 design §7.2). The phone writes
 * `request/header` and flushes before it calls the model, so a request that got nothing back
 * leaves the same log whether it went out or not. A step or a log that ends on such a request,
 * and an attempt a steer cut off before anything came back (the next attempt's number skips it),
 * are refused when loaded, with one fixed reason; a stop once the attempt has a non-empty text
 * prefix the log can hold is imported.
 * The logs of the first tests are written by the product's loop with a fake model.
 */
@Timeout(60)
class LiveLogRequestsTest {
    @TempDir
    lateinit var temp: Path

    private val authored = AuthoredScenarios.STEER_MID_REPLY

    private val scenario =
        ReplayFiles.scenario(
            SnapshotMode.fixtures
                .resolve(authored.name)
                .resolve(ReplayFiles.SCENARIO)
                .readText(),
        )

    private val settings = TaskStarted(scenario.task.level, scenario.task.unattended)

    private fun input(text: String) = UserInput(listOf(Part.Text(text)))

    private fun TestScope.harness(model: FakeChatModel) = ReplayHarness(this, scenario, model, authored::screen)

    /** [log] as a session pulled from a phone, with a `live.json` of the scenario's settings. */
    private fun pulled(log: SessionLog): Path = pulled(FixtureTexts.canonical(log))

    private fun pulled(log: String): Path {
        val dir = Files.createTempDirectory(temp, "pulled-")
        val manifest =
            LiveManifest(
                LiveManifest.FORMAT,
                LivePool.TUNING,
                LiveMode.B,
                emulator = true,
                "a synthetic session of the requests test",
                PULLED_COMMIT,
                scenario.model.capabilities,
                scenario.assembly,
                scenario.device,
            )
        dir.resolve(LiveLogSource.MANIFEST).writeText(LiveManifest.encode(manifest))
        dir.resolve(ReplayFiles.SESSION).writeText(log)
        return dir
    }

    /** Why [LiveLogSource.load] refused [dir], or `"loaded"` when it did not. */
    private fun refusal(dir: Path): String =
        try {
            LiveLogSource.load(dir, NAME, KEYS, SAME_BUILD, unclassified = emptyList()).let { "loaded" }
        } catch (refused: IllegalArgumentException) {
            // What the test checks.
            refused.message.orEmpty()
        }

    private fun normalized(log: SessionLog): String = FixtureTexts.normalized(log, emptyList()).session

    /** A log, and how many requests the model got while it was written. */
    private class Run(
        val log: SessionLog,
        val calls: Int,
    )

    /** The user's task, the model streams [delivered] (or nothing) and hangs, and the user stops. */
    private suspend fun TestScope.stoppedWhileWaiting(delivered: String?): Run {
        val model = FakeChatModel(scenario.model).hangs(delivered)
        val harness = harness(model)
        val runtime = AgentLoop.start(harness.setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
        runtime.followup(input("看看微信里有谁"))
        model.awaitStarted(1)
        runtime.stop(StopCause.USER)
        runtime.phase.first { it is Phase.Stopped }
        assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
        return Run(harness.log(), harness.tape.requests.size)
    }

    /** The user's task, and the user stops it while the `request/header` is flushed, before the call. */
    private suspend fun TestScope.stoppedAtFlush(): Run {
        val harness = harness(FakeChatModel(scenario.model))
        lateinit var stop: () -> Unit
        var stopped = false
        val storage =
            object : StoragePort by harness.storage {
                override suspend fun openAppender(path: StoragePath): StorageAppender {
                    val appender = harness.storage.openAppender(path)
                    return object : StorageAppender by appender {
                        override suspend fun sync() {
                            appender.sync()
                            if (!stopped &&
                                harness
                                    .log()
                                    .records
                                    .last()
                                    .event is RequestHeader
                            ) {
                                stopped = true
                                stop()
                            }
                        }
                    }
                }
            }
        val setup = harness.setup.copy(files = SessionFiles(storage, harness.files.dir))
        val runtime = AgentLoop.start(setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
        stop = { runtime.stop(StopCause.USER) }
        runtime.followup(input("看看微信里有谁"))
        runtime.phase.first { it is Phase.Stopped }
        assertTrue(stopped, "the stop came at the header's flush")
        assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
        return Run(harness.log(), harness.tape.requests.size)
    }

    private fun seqOf(
        log: SessionLog,
        what: (SessionEvent) -> Boolean,
    ): Long = log.records.single { what(it.event) }.seq

    @Test
    fun `a stop before anything came back logs the same with or without the request, and is refused`() =
        runTest(timeout = 30.seconds) {
            val sent = stoppedWhileWaiting(delivered = null)
            val unsent = stoppedAtFlush()
            assertEquals(listOf(1, 0), listOf(sent.calls, unsent.calls))
            assertEquals(normalized(sent.log), normalized(unsent.log), "the log cannot tell the two apart")
            for ((run, label) in listOf(sent to "sent", unsent to "not sent")) {
                val end = seqOf(run.log) { it is StepEnded }
                val want = "seq $end: the step ended before its last request got anything back; $UNPLACED"
                val refused = refusal(pulled(run.log))
                assertTrue(want in refused, "$label: $refused")
            }
        }

    @Test
    fun `a steer before anything came back skips an attempt, and is refused`() =
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).hangs().answers("有张三。")
            val harness = harness(model)
            val runtime = AgentLoop.start(harness.setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
            runtime.followup(input("看看微信里有谁"))
            model.awaitStarted(1)
            runtime.steer(input("只要告诉我有没有张三"))
            runtime.phase.first { it is Phase.Done }
            assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
            val log = harness.log()
            assertEquals(2, harness.tape.requests.size)
            assertEquals(listOf(2), log.records.mapNotNull { (it.event as? AssistantMessage)?.attempt })
            val reply = seqOf(log) { it is AssistantMessage }
            val refused = refusal(pulled(log))
            assertTrue("seq $reply: $SKIPPED" in refused, refused)
        }

    @Test
    fun `steer-mid-reply without its prefix is refused`() {
        // fix05 R1: the steer came before the first delta, so no interrupted reply is logged.
        val dropped = 10L
        val log =
            SessionCodec().read(
                Tokens
                    .materializeSession(
                        SnapshotMode.fixtures
                            .resolve(authored.name)
                            .resolve(ReplayFiles.SESSION)
                            .readText(),
                    ).toByteArray(),
            )
        assertTrue((log.records.single { it.seq == dropped }.event as AssistantMessage).interrupted)
        val after = { seq: Long -> if (seq > dropped) seq - 1 else seq }
        val records =
            log.records.filter { it.seq != dropped }.map { record ->
                val event = record.event
                val renumbered = record.copy(seq = after(record.seq), sources = record.sources.map(after))
                if (event is ToolStarted) {
                    renumbered.copy(
                        event = event.copy(verdictSeq = after(event.verdictSeq)),
                    )
                } else {
                    renumbered
                }
            }
        val refused = refusal(pulled(FixtureTexts.canonical(log.copy(records = records))))
        assertTrue("seq 12: $SKIPPED" in refused, refused)
    }

    @Test
    fun `a stop after a non-empty text prefix is imported and records as the phone's log`() {
        lateinit var run: Run
        runTest(timeout = 30.seconds) { run = stoppedWhileWaiting(delivered = "我先看看") }
        assertEquals(1, run.calls)
        assertEquals(
            listOf(true),
            run.log.records.mapNotNull { (it.event as? AssistantMessage)?.interrupted },
            "the stop kept the prefix",
        )
        val source = LiveLogSource.load(pulled(run.log), NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        val dir = temp.resolve("sessions").resolve(NAME)
        runTest { SessionRecorder.record(this, source, dir, temp.resolve("work"), gitleaks()) }
        assertEquals(source.expected, dir.resolve(ReplayFiles.SESSION).readText())
        assertEquals(1, dir.resolve(ReplayFiles.REQUESTS).readLines().size, "the one request the phone sent")
    }

    private fun gitleaks(): Path {
        val script = temp.resolve("gitleaks")
        if (!script.exists()) {
            script.writeText("#!/bin/sh\nexit 0\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    private val observeTapLog: SessionLog =
        SessionCodec()
            .read(
                Tokens
                    .materializeSession(
                        SnapshotMode.fixtures
                            .resolve("observe-tap")
                            .resolve(ReplayFiles.SESSION)
                            .readText(),
                    ).toByteArray(),
            )

    private val observeTap: List<SessionRecord> = observeTapLog.records

    private val header: RequestHeader = observeTap.firstNotNullOf { it.event as? RequestHeader }

    /** observe-tap up to its first `step/start` (turn 1, step 1, seq 7), then [events] from seq 8. */
    private fun stepWith(vararg events: SessionEvent): List<SessionRecord> {
        val opened = observeTap.take(observeTap.indexOfFirst { it.event is StepStarted } + 1)
        check(opened.last().seq == 7L)
        return opened + events.mapIndexed { i, event -> SessionRecord(8L + i, 0, event) }
    }

    private fun reply(attempt: Int) =
        AssistantMessage(attempt, header.provider, header.model, listOf(Part.Text("好的。")), StopReason.END_TURN)

    private fun prefix(attempt: Int) =
        AssistantMessage(attempt, header.provider, header.model, listOf(Part.Text("我先")), null, interrupted = true)

    private fun failure(attempt: Int) = AssistantAttempt(attempt, ModelErrorKind.NETWORK, "offline")

    private fun retry(attempt: Int) = RequestRetry(attempt, 1_000, ModelErrorKind.NETWORK)

    private val steer = UserMessage(UserMessageKind.USER, listOf(Part.Text("只要张三")))

    private fun done(step: Int = 1) =
        arrayOf(StepEnded(1, step, StepOutcome.COMPLETED), TurnEnded(1, TurnEndReason.COMPLETED))

    private fun stopped(step: Int = 1) =
        arrayOf(
            StepEnded(1, step, StepOutcome.CANCELLED),
            TurnEnded(1, TurnEndReason.STOPPED),
            TaskStopped(StopCause.USER),
        )

    private val nextStep = arrayOf(StepEnded(1, 1, StepOutcome.COMPLETED), StepStarted(1, 2))

    @Test
    fun `a request the log cannot place is refused at its seq`() {
        val ended = "the step ended before its last request got anything back; $UNPLACED"
        val cells =
            mapOf(
                "a reply" to (stepWith(header, reply(1), *done()) to emptyList()),
                "the log ends in the step" to
                    (
                        stepWith(header) to
                            listOf(
                                "seq 8: the log ends before the step's last request got anything back; $UNPLACED",
                                "seq 8: $IN_TURN",
                            )
                    ),
                "a stop before anything came back" to (stepWith(header, *stopped()) to listOf("seq 9: $ended")),
                "a stop after a prefix" to (stepWith(header, prefix(1), *stopped()) to emptyList()),
                "a failure that ends the step" to (
                    stepWith(
                        header,
                        failure(1),
                        StepEnded(1, 1, StepOutcome.FAILED),
                        TurnEnded(1, TurnEndReason.FAILED),
                    ) to
                        emptyList()
                ),
                "a prefix and its failure, a retry and a reply" to
                    (stepWith(header, prefix(1), failure(1), retry(2), reply(2), *done()) to emptyList()),
                "a retry stopped before anything came back" to
                    (stepWith(header, failure(1), retry(2), *stopped()) to listOf("seq 11: $ended")),
                "a steer after a prefix, then a reply" to
                    (stepWith(header, prefix(1), steer, reply(2), *done()) to emptyList()),
                "a steer after a prefix, then a stop before anything came back" to
                    (stepWith(header, prefix(1), steer, *stopped()) to listOf("seq 11: $ended")),
                "a steer before anything came back" to
                    (stepWith(header, steer, reply(2), *done()) to listOf("seq 10: $SKIPPED")),
                "a steer taken before the first attempt" to (stepWith(steer, header, reply(1), *done()) to emptyList()),
                "a steer in a retry's wait" to
                    (stepWith(header, failure(1), retry(2), steer, reply(2), *done()) to emptyList()),
                "a steer that cut a retry off before anything came back" to (
                    stepWith(header, failure(1), retry(2), steer, reply(3), *done()) to
                        listOf("seq 12: $SKIPPED")
                ),
                "a second step counts its attempts from 1" to
                    (stepWith(header, reply(1), *nextStep, reply(1), *done(2)) to emptyList()),
                "a second step stopped before anything came back" to
                    (stepWith(header, reply(1), *nextStep, *stopped(2)) to listOf("seq 12: $ended")),
                "a steer before anything came back in a second step" to
                    (stepWith(header, reply(1), *nextStep, steer, reply(2), *done(2)) to listOf("seq 13: $SKIPPED")),
                "a steer taken between steps, then a stop" to (
                    stepWith(
                        header,
                        reply(1),
                        StepEnded(1, 1, StepOutcome.COMPLETED),
                        steer,
                        *stopped().drop(1).toTypedArray(),
                    ) to
                        emptyList()
                ),
            )
        assertEquals(cells.mapValues { it.value.second }, cells.mapValues { LiveLogSource.refusals(it.value.first) })
    }

    @Test
    fun `a stop after a steer is refused as the steer's cut only while a request waited`() {
        val spliced =
            InboxSpliced(
                InboxQueue.NEXT_STEP,
                removed = 0,
                added = listOf(InboxEntry(InboxEntryKind.STEER, listOf(Part.Text("只要张三")))),
            )
        val cleared = InboxSpliced(InboxQueue.NEXT_STEP, removed = 1)
        val ended = "the step ended before its last request got anything back; $UNPLACED"
        val stopWithSteer = arrayOf(spliced, cleared, prefix(2), *stopped())
        val cells =
            mapOf(
                "a stop after the steer's cut" to
                    (stepWith(header, spliced, prefix(1), cleared, *stopped()) to listOf("seq 14: $STEERING")),
                "a stop with the steer, before its cut" to
                    (stepWith(header, spliced, cleared, prefix(1), *stopped()) to listOf("seq 14: $STEERING")),
                "a stop after the steer was taken" to
                    (stepWith(header, spliced, prefix(1), cleared, steer, prefix(2), *stopped()) to emptyList()),
                "a stop after a steer in a retry's backoff" to
                    (stepWith(header, failure(1), retry(2), spliced, cleared, *stopped()) to listOf("seq 13: $ended")),
                "a stop with a steer in a retry, its clear before the retry's reply" to (
                    stepWith(header, failure(1), retry(2), spliced, cleared, prefix(2), *stopped()) to
                        listOf("seq 16: $IN_RETRY")
                ),
                "a stop after a steer's cut of a retry, its clear after the retry's reply" to (
                    stepWith(header, failure(1), retry(2), spliced, prefix(2), cleared, *stopped()) to
                        listOf("seq 16: $STEERING")
                ),
                "a steer in a retry's backoff taken, then a stop with a steer in the next attempt" to (
                    stepWith(header, failure(1), retry(2), spliced, cleared, steer, *stopWithSteer) to
                        listOf("seq 19: $STEERING")
                ),
            )
        assertEquals(cells.mapValues { it.value.second }, cells.mapValues { LiveLogSource.refusals(it.value.first) })
    }

    @Test
    fun `runtime context after an attempt is refused, as a log shape replay does not assemble`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val hook =
                Interceptor<RequestFailure, Recovery> { failure, _ ->
                    failure.log.appendRuntimeContext(listOf(Part.Text("synthetic context")))
                    Recovery.Fail
                }
            val harness = harness(FakeChatModel(scenario.model).fails(ModelError.Network("synthetic offline")))
            val setup = harness.setup.copy(interceptors = harness.setup.interceptors.copy(requestError = listOf(hook)))
            val runtime = AgentLoop.start(setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
            runtime.followup(input("看看微信里有谁"))
            testScheduler.runCurrent()
            assertEquals(Phase.Idle, runtime.phase.value)
            assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
            assertEquals(1, harness.tape.requests.size)
            log = harness.log()
        }
        val context = seqOf(log) { it is UserMessage && it.kind == UserMessageKind.RUNTIME_CONTEXT }
        assertTrue(log.records.single { it.event is AssistantAttempt }.seq < context, "the hook ran after the attempt")
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq $context: $BEYOND", refusal(dir))
    }

    @Test
    fun `a second outcome of an attempt, or runtime context after one, is refused at its seq`() {
        val context = UserMessage(UserMessageKind.RUNTIME_CONTEXT, listOf(Part.Text("synthetic context")))
        val input =
            InboxSpliced(
                InboxQueue.NEXT_TURN,
                removed = 0,
                added = listOf(InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text("再看看李四")))),
            )
        val failed = arrayOf(StepEnded(1, 1, StepOutcome.FAILED), TurnEnded(1, TurnEndReason.FAILED))
        val cells =
            mapOf(
                "a reply twice" to (stepWith(header, reply(1), reply(1), *done()) to listOf("seq 10: $TWICE")),
                "a failure twice" to
                    (stepWith(header, failure(1), failure(1), *failed) to listOf("seq 10: $TWICE")),
                "a reply after its attempt's failure" to
                    (stepWith(header, failure(1), reply(1), *done()) to listOf("seq 10: $TWICE")),
                "a prefix, then a reply of its attempt" to
                    (stepWith(header, prefix(1), reply(1), *done()) to listOf("seq 10: $TWICE")),
                "a failure, then a prefix of its attempt" to
                    (stepWith(header, failure(1), prefix(1), *failed) to listOf("seq 10: $TWICE")),
                "an earlier attempt after a later one" to (
                    stepWith(header, failure(1), retry(2), failure(2), retry(3), reply(1), *done()) to
                        listOf("seq 13: $TWICE")
                ),
                "a prefix and its failure" to (stepWith(header, prefix(1), failure(1), *failed) to emptyList()),
                "a prefix, an input, then its failure" to
                    (stepWith(header, prefix(1), input, failure(1), *failed) to listOf("seq 11: $BETWEEN")),
                "runtime context after a failed attempt" to
                    (stepWith(header, failure(1), context, *failed) to listOf("seq 10: $BEYOND")),
                "runtime context after a reply, in its step" to
                    (stepWith(header, reply(1), context, *done()) to listOf("seq 10: $BEYOND")),
                "runtime context before the step's first attempt" to
                    (stepWith(context, header, reply(1), *done()) to emptyList()),
            )
        assertEquals(cells.mapValues { it.value.second }, cells.mapValues { LiveLogSource.refusals(it.value.first) })
    }

    @Test
    fun `an input the intake writes between a prefix and its failure is refused with a fixed reason`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).fails(ModelError.Auth("synthetic refusal"), "我先")
            val harness = harness(model)
            lateinit var inject: () -> Unit
            var injected = false
            val storage =
                object : StoragePort by harness.storage {
                    override suspend fun openAppender(path: StoragePath): StorageAppender {
                        val appender = harness.storage.openAppender(path)
                        return object : StorageAppender by appender {
                            override suspend fun append(bytes: ByteArray) {
                                appender.append(bytes)
                                val last =
                                    harness
                                        .log()
                                        .records
                                        .last()
                                        .event
                                if (!injected && last is AssistantMessage && last.interrupted) {
                                    injected = true
                                    inject()
                                    // The intake writes while the runtime is between the two appends.
                                    delay(1)
                                }
                            }
                        }
                    }
                }
            val setup = harness.setup.copy(files = SessionFiles(storage, harness.files.dir))
            val runtime = AgentLoop.start(setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
            inject = { runtime.inject(ContextInput("synthetic-timer", listOf(Part.Text("十点了")))) }
            runtime.followup(input("看看微信里有谁"))
            model.awaitStarted(1)
            runtime.phase.first { it is Phase.Idle }
            testScheduler.runCurrent()
            assertTrue(injected, "the input came as the prefix was written")
            assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
            log = harness.log()
        }
        val prefixAt = seqOf(log) { it is AssistantMessage }
        val failureAt = seqOf(log) { it is AssistantAttempt }
        val written = log.records.filter { it.seq in prefixAt + 1 until failureAt }.map { it.event::class }
        assertEquals(listOf(InboxSpliced::class), written, "the intake's record, between the two")
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq $failureAt: $BETWEEN", refusal(pulled(log)))
    }

    @Test
    fun `observe-tap with its last reply twice is refused when loaded`() {
        val close = observeTap.indexOfLast { it.event is StepEnded }
        val reply = observeTap[close - 1]
        val records =
            observeTap.take(close) + reply.copy(seq = reply.seq + 1) +
                observeTap.drop(close).map { it.copy(seq = it.seq + 1) }
        val dir = pulled(observeTapLog.copy(records = records))
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${reply.seq + 1}: $TWICE", refusal(dir))
    }

    @Test
    fun `a log the runtime stopped writing in is refused, as a stop past its deadline leaves it`() {
        // observe-tap ends between turns; a followup accepted there, then a stop's clear of it.
        val accepted =
            InboxSpliced(
                InboxQueue.NEXT_TURN,
                removed = 0,
                added = listOf(InboxEntry(InboxEntryKind.FOLLOWUP, listOf(Part.Text("再看看李四")))),
            )
        val end = observeTap.last().seq
        val cleared =
            observeTap +
                SessionRecord(end + 1, 0, accepted) +
                SessionRecord(end + 2, 0, InboxSpliced(InboxQueue.NEXT_TURN, removed = 1))
        val cells =
            mapOf(
                "the log ends after a reply, in its step" to (stepWith(header, reply(1)) to "seq 9: $IN_TURN"),
                "the log ends after the step, in its turn" to
                    (stepWith(header, reply(1), StepEnded(1, 1, StepOutcome.COMPLETED)) to "seq 10: $IN_TURN"),
                "turn/end (STOPPED) without task/stopped" to (
                    stepWith(header, prefix(1), *stopped().dropLast(1).toTypedArray()) to "seq 11: $NOT_STOPPED"
                ),
                "a stop that finished" to (stepWith(header, prefix(1), *stopped()) to null),
                "a stop between turns, after its inbox clear" to (cleared to "seq ${end + 2}: $NOT_STOPPED_CLEARED"),
                "a stop between turns that finished" to
                    (cleared + SessionRecord(end + 3, 0, TaskStopped(StopCause.USER)) to null),
            )
        val got =
            cells.mapValues { (_, cell) ->
                val dir = pulled(observeTapLog.copy(records = cell.first))
                (cell.second?.let { "${LiveLogSource.NOT_IMPORTED}: $it" } ?: "loaded") to refusal(dir)
            }
        assertEquals(emptyMap<String, Pair<String, String>>(), got.filterValues { (want, refused) -> want != refused })
    }

    @Test
    fun `each request is derived with the latest request header`() {
        // fix05 a2-r1 N1: taking the first header went unseen, every fixture has one. Two steps,
        // the second with a header of another level: the product asks for each level in turn.
        val low = header.copy(reasoning = ReasoningLevel.LOW)
        val high = header.copy(reasoning = ReasoningLevel.HIGH)
        val records = stepWith(low, reply(1), *nextStep, high, reply(1), *done(2))
        val source =
            LiveLogSource.load(
                pulled(observeTapLog.copy(records = records)),
                NAME,
                KEYS,
                SAME_BUILD,
                unclassified = emptyList(),
            )
        val model = source.model()
        val prepared =
            listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH).map { level ->
                val settings = model.prepare(level)
                runTest { model.complete(low.toRequest(emptyList())) {} }
                settings.reasoning
            }
        assertEquals(listOf(ReasoningLevel.LOW, ReasoningLevel.HIGH), prepared)
    }

    private companion object {
        const val NAME = "requests"
        val KEYS = listOf("not-a-real-key")

        /** The fixed reason of every refusal here. */
        const val UNPLACED = "whether it was sent cannot be told from the log"

        const val CUT = "a steer cut that one off before anything came back; $UNPLACED"

        /** The refusal of an attempt a steer cut off in a step's first attempt. */
        const val SKIPPED = "an attempt of the step after one that got nothing back: $CUT"

        const val STEERING =
            "a stop while a steer was cutting the request off, before the runtime took it: replay gives a stop " +
                "only where the runtime waits"

        const val IN_RETRY =
            "a stop with a steer in a retry, the stop clearing the steer before the retry's interrupted reply: the " +
                "log does not tell whether the steer or the stop cut the retry off, and replay gives a stop only " +
                "where the runtime waits"

        const val BEYOND =
            "runtime context after an attempt of the step: a log shape beyond what replay's request assembly supports"

        const val IN_TURN =
            "the log ends inside a turn: the runtime stopped writing (a crash, or a stop past its deadline), " +
                "and replay cannot end a run so"

        const val NOT_STOPPED =
            "turn/end (STOPPED) is not followed by task/stopped: the runtime stopped writing (a crash, or a stop " +
                "past its deadline), and replay cannot end a run so"

        const val NOT_STOPPED_CLEARED =
            "the inbox cleared between turns is not followed by task/stopped: the runtime stopped writing (a crash, " +
                "or a stop past its deadline), and replay cannot end a run so"

        /** The refusal of a failure with records between it and its interrupted prefix. */
        const val BETWEEN =
            "the failure of an attempt of the step, with records between it and its interrupted prefix: the " +
                "log is valid, but current replay does not support records between a prefix and its failure"

        /** The refusal of a second outcome of an attempt. */
        const val TWICE =
            "a second outcome of an attempt of the step: the runtime writes one per attempt, " +
                "a failure after its own prefix aside"
    }
}
