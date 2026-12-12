package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.ContextInput
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.InboxEntryKind
import dev.phoneagent.core.session.InboxQueue
import dev.phoneagent.core.session.InboxSpliced
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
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
 * A stop after a steer, in logs the product's loop writes with a fake model, through import and
 * recording. A stop once the steer was taken, in the next attempt, records as the phone's log. A
 * stop while a steer was cutting the request off, before the runtime took it, is refused when
 * loaded: the runtime goes from the cut to taking the steer without waiting for anything, and
 * replay gives a stop only where the runtime waits. Such a stop was given after the steer's
 * interrupted reply, which is not one of the stop's own records; a stop that clears both queues of
 * the inbox was given before both clears. A steer in a retry's backoff cuts no request: a stop
 * after it is refused as a request that got nothing back, not as a steer's cut. A stop with a
 * steer while a retry is out clears the steer before the retry's interrupted reply, which the
 * stop writes: it is refused as the two together, the log not telling which cut the retry off.
 */
@Timeout(60)
class LiveLogStopsTest {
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

    /** [log] as a session pulled from a phone, with a `live.json` of the scenario's settings on a phone. */
    private fun pulled(log: SessionLog): Path {
        val dir = Files.createTempDirectory(temp, "pulled-")
        val manifest =
            LiveManifest(
                LiveManifest.FORMAT,
                LivePool.TUNING,
                LiveMode.B,
                emulator = true,
                "a synthetic session of the stops test",
                PULLED_COMMIT,
                scenario.model.capabilities,
                onPhone(scenario.assembly),
                scenario.device,
            )
        dir.resolve(LiveLogSource.MANIFEST).writeText(LiveManifest.encode(manifest))
        dir.resolve(ReplayFiles.SESSION).writeText(FixtureTexts.canonical(log))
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

    private fun gitleaks(): Path {
        val script = temp.resolve("gitleaks")
        if (!script.exists()) {
            script.writeText("#!/bin/sh\nexit 0\n")
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        }
        return script
    }

    /**
     * The user's task; once [ready] returns (by default, once the model has the first request) the
     * user steers, and [stop] stops the task at its point. [steered] is called as each record is
     * appended, once the steer was given, with the stop and the record's event.
     */
    private suspend fun TestScope.run(
        model: FakeChatModel,
        steered: (stop: () -> Unit, last: Any?) -> Unit = { _, _ -> },
        ready: suspend () -> Unit = { model.awaitStarted(1) },
        stop: suspend (TaskRuntime) -> Unit,
    ): SessionLog {
        val harness = ReplayHarness(this, scenario, model, authored::screen)
        lateinit var runtime: TaskRuntime
        var steer = false
        val storage =
            object : StoragePort by harness.storage {
                override suspend fun openAppender(path: StoragePath): StorageAppender {
                    val appender = harness.storage.openAppender(path)
                    return object : StorageAppender by appender {
                        override suspend fun append(bytes: ByteArray) {
                            appender.append(bytes)
                            val last = harness.log().records.last()
                            if (steer) steered({ runtime.stop(StopCause.USER) }, last.event)
                        }
                    }
                }
            }
        val setup = harness.setup.copy(files = SessionFiles(storage, harness.files.dir))
        runtime = AgentLoop.start(setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
        runtime.followup(input("看看微信里有谁"))
        ready()
        steer = true
        runtime.steer(input("只要告诉我有没有张三"))
        stop(runtime)
        runtime.phase.first { it is Phase.Stopped }
        assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
        return harness.log()
    }

    private fun seqOf(
        log: SessionLog,
        what: (Any) -> Boolean,
    ): Long = log.records.last { what(it.event) }.seq

    @Test
    fun `a stop after the steer was taken, in the next attempt, records as the phone's log`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).hangs("我先").hangs("再看")
            log =
                run(model) { runtime ->
                    model.awaitStarted(2)
                    runtime.stop(StopCause.USER)
                }
        }
        val interrupted = log.records.mapNotNull { (it.event as? AssistantMessage)?.takeIf { m -> m.interrupted } }
        assertEquals(listOf(1, 2), interrupted.map { it.attempt }, "the steer's prefix, then the stop's")
        val pulled = pulled(log)
        assertEquals("loaded", refusal(pulled), "a stop after the steer was taken is imported")
        val source = LiveLogSource.load(pulled, NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        val dir = temp.resolve("sessions").resolve(NAME)
        runTest { SessionRecorder.record(this, source, dir, temp.resolve("work"), gitleaks()) }
        assertEquals(source.expected, dir.resolve(ReplayFiles.SESSION).readText())
        assertEquals(2, dir.resolve(ReplayFiles.REQUESTS).readLines().size, "the two requests the phone sent")
    }

    @Test
    fun `a stop right after a steer cut the reply off is refused, and was given after that reply`() {
        lateinit var log: SessionLog
        var stopped = false
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).hangs("我先").hangs("再看")
            val atTheCut = { stop: () -> Unit, last: Any? ->
                if (!stopped && last is AssistantMessage && last.interrupted) {
                    stopped = true
                    stop()
                }
            }
            log = run(model, atTheCut) {}
        }
        assertTrue(stopped, "the stop came as the steer's interrupted reply was written")
        val reply = seqOf(log) { it is AssistantMessage }
        val stop = UserScript.of(log.records).filterIsInstance<Stimulus.Stop>().single()
        assertEquals(reply, stop.after, "where the stop was given")
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqOf(log) { it is TaskStopped }}: $CUT", refusal(dir))
    }

    @Test
    fun `a stop given with a steer, before the steer cut anything, is refused`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).hangs("我先")
            log = run(model) { runtime -> runtime.stop(StopCause.USER) }
        }
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqOf(log) { it is TaskStopped }}: $CUT", refusal(dir))
    }

    @Test
    fun `a stop that clears both queues was given before both clears, and records as the phone's log`() {
        lateinit var log: SessionLog
        var before = 0L
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).hangs("我先")
            val harness = ReplayHarness(this, scenario, model, authored::screen)
            val runtime = AgentLoop.start(harness.setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
            runtime.followup(input("看看微信里有谁"))
            model.awaitStarted(1)
            runtime.followup(input("再看看李四"))
            runtime.inject(ContextInput("synthetic-timer", listOf(Part.Text("十点了"))))
            testScheduler.runCurrent()
            before = harness.log().lastSeq
            runtime.stop(StopCause.USER)
            runtime.phase.first { it is Phase.Stopped }
            assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
            log = harness.log()
        }
        val clears = log.records.filter { it.seq > before }.mapNotNull { (it.event as? InboxSpliced)?.queue }
        assertEquals(listOf(InboxQueue.NEXT_TURN, InboxQueue.NEXT_STEP), clears, "the stop cleared both queues")
        val stop = UserScript.of(log.records).filterIsInstance<Stimulus.Stop>().single()
        assertEquals(before, stop.after, "where the stop was given")
        val source = LiveLogSource.load(pulled(log), NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        val dir = temp.resolve("sessions").resolve(NAME)
        runTest { SessionRecorder.record(this, source, dir, temp.resolve("work"), gitleaks()) }
        assertEquals(source.expected, dir.resolve(ReplayFiles.SESSION).readText())
    }

    @Test
    fun `a stop after a steer while a tool runs, with no request waiting, records as the phone's log`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model =
                FakeChatModel(scenario.model)
                    .calls(call("c1", "phone_observe", """{"reason":"看看会话列表"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s7","ref":"e3","reason":"打开张三的会话"}"""))
            val acting = CompletableDeferred<Unit>()
            val harness =
                ReplayHarness(this, scenario, model) { analyzer, current ->
                    val port = authored.screen(analyzer, current)
                    // Snapshots analyzed, as the phone's port gives them; the tap runs until the stop.
                    object : ScreenPort by port {
                        override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot =
                            analyzer.analyzed(port.snapshot(options))

                        override suspend fun act(
                            action: UiAction,
                            on: SnapshotId?,
                            judged: SnapshotId?,
                            check: ActionCheck,
                        ): ActionOutcome {
                            acting.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
            val runtime = AgentLoop.start(harness.setup, ReplayHarness.SESSION, settings, harness.runtimeScope())
            runtime.followup(input("看看微信里有谁"))
            acting.await()
            runtime.steer(input("只要告诉我有没有张三"))
            testScheduler.runCurrent()
            runtime.stop(StopCause.USER)
            runtime.phase.first { it is Phase.Stopped }
            assertTrue(harness.uncaught.isEmpty(), harness.uncaught.toString())
            log = harness.log()
        }
        val steer = seqOf(log) { it is InboxSpliced && it.added.any { e -> e.kind == InboxEntryKind.STEER } }
        assertTrue(steer < seqOf(log) { it is ScreenActed }, "the steer came while the tap ran")
        val pulled = pulled(log)
        assertEquals("loaded", refusal(pulled))
        val source = LiveLogSource.load(pulled, NAME, KEYS, SAME_BUILD, unclassified = emptyList())
        val dir = temp.resolve("sessions").resolve(NAME)
        runTest { SessionRecorder.record(this, source, dir, temp.resolve("work"), gitleaks()) }
        assertEquals(source.expected, dir.resolve(ReplayFiles.SESSION).readText())
    }

    /** The seqs of the retry, the steer, the stop's clear and the retry's interrupted reply in [log]. */
    private fun retryRecords(log: SessionLog): List<Long> =
        listOf(
            seqOf(log) { it is RequestRetry },
            seqOf(log) { it is InboxSpliced && it.added.any { e -> e.kind == InboxEntryKind.STEER } },
            seqOf(log) { it is InboxSpliced && it.added.isEmpty() && it.removed > 0 },
            seqOf(log) { it is AssistantMessage && it.interrupted && it.attempt == 2 },
        )

    @Test
    fun `a stop right after a steer while a retry is out is refused as the two together`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).fails(ModelError.RateLimited(1_000), "我先").hangs("再看")
            log = run(model, ready = { model.awaitStarted(2) }) { runtime -> runtime.stop(StopCause.USER) }
        }
        val order = retryRecords(log)
        val retry = order.first()
        assertEquals(listOf(retry, retry + 1, retry + 2, retry + 3), order, "the stop's clear, then the reply")
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqOf(log) { it is TaskStopped }}: $IN_RETRY", refusal(dir))
    }

    @Test
    fun `a stop after a steer cut a retry off is refused as the steer's cut`() {
        lateinit var log: SessionLog
        var stopped = false
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).fails(ModelError.RateLimited(1_000), "我先").hangs("再看")
            val atTheCut = { stop: () -> Unit, last: Any? ->
                if (!stopped && last is AssistantMessage && last.interrupted) {
                    stopped = true
                    stop()
                }
            }
            log = run(model, atTheCut, ready = { model.awaitStarted(2) }) {}
        }
        assertTrue(stopped, "the stop came as the steer's interrupted reply was written")
        val order = retryRecords(log)
        val retry = order.first()
        assertEquals(listOf(retry, retry + 1, retry + 3, retry + 2), order, "the reply, then the stop's clear")
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqOf(log) { it is TaskStopped }}: $CUT", refusal(dir))
    }

    @Test
    fun `a stop after a steer in a retry's backoff is refused as unplaced, not as a steer's cut`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).fails(ModelError.RateLimited(30_000), "我先")
            val inBackoff: suspend () -> Unit = {
                model.awaitStarted(1)
                testScheduler.runCurrent()
            }
            log = run(model, ready = inBackoff) { runtime -> runtime.stop(StopCause.USER) }
        }
        val retry = seqOf(log) { it is RequestRetry }
        assertEquals(
            retry + 1,
            seqOf(log) {
                it is InboxSpliced &&
                    it.added.any { e ->
                        e.kind == InboxEntryKind.STEER
                    }
            },
        )
        assertEquals(1, log.records.count { it.event is AssistantAttempt }, "the retry was never sent")
        val ended = seqOf(log) { it is StepEnded }
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq $ended: $ENDED", refusal(dir))
    }

    @Test
    fun `a steer taken in a retry's backoff, then a steer and a stop in the next attempt, is the steer's cut`() {
        lateinit var log: SessionLog
        runTest(timeout = 30.seconds) {
            val model = FakeChatModel(scenario.model).fails(ModelError.RateLimited(30_000), "我先").hangs("再看")
            val inBackoff: suspend () -> Unit = {
                model.awaitStarted(1)
                testScheduler.runCurrent()
            }
            log =
                run(model, ready = inBackoff) { runtime ->
                    model.awaitStarted(2)
                    runtime.steer(input("算了，看看李四"))
                    runtime.stop(StopCause.USER)
                }
        }
        val retry = seqOf(log) { it is RequestRetry }
        val taken = seqOf(log) { it is UserMessage && it.kind == UserMessageKind.USER }
        val steer = seqOf(log) { it is InboxSpliced && it.added.any { e -> e.kind == InboxEntryKind.STEER } }
        assertTrue(retry < taken && taken < steer, "the first steer was taken after the retry, before the second")
        val dir = pulled(log)
        assertEquals("${LiveLogSource.NOT_IMPORTED}: seq ${seqOf(log) { it is TaskStopped }}: $CUT", refusal(dir))
    }

    private companion object {
        const val NAME = "stops"
        val KEYS = listOf("not-a-real-key")

        /** The fixed reason a step is refused with when its last request got nothing back. */
        const val ENDED =
            "the step ended before its last request got anything back; whether it was sent cannot be told from " +
                "the log"

        /** The fixed reason a stop with a steer while a retry is out is refused with. */
        const val IN_RETRY =
            "a stop with a steer in a retry, the stop clearing the steer before the retry's interrupted reply: the " +
                "log does not tell whether the steer or the stop cut the retry off, and replay gives a stop only " +
                "where the runtime waits"

        /** The fixed reason a stop in a steer's cut is refused with. */
        const val CUT =
            "a stop while a steer was cutting the request off, before the runtime took it: replay gives a stop " +
                "only where the runtime waits"
    }
}
