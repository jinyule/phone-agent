package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.ClearOwnApp
import dev.phoneagent.eval.device.ContentReadStatus
import dev.phoneagent.eval.device.ContentWriteStdin
import dev.phoneagent.eval.device.DebugToolServerDisable
import dev.phoneagent.eval.device.DebugToolServerEnable
import dev.phoneagent.eval.device.DumpsysAccessibility
import dev.phoneagent.eval.device.DumpsysAlarm
import dev.phoneagent.eval.device.DumpsysWindowFocus
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Forward
import dev.phoneagent.eval.device.ForwardList
import dev.phoneagent.eval.device.ForwardRemove
import dev.phoneagent.eval.device.GatedAdb
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.Install
import dev.phoneagent.eval.device.Key
import dev.phoneagent.eval.device.KeyEvent
import dev.phoneagent.eval.device.ListPackages
import dev.phoneagent.eval.device.OwnApkPath
import dev.phoneagent.eval.device.PidofHelper
import dev.phoneagent.eval.device.PortMapping
import dev.phoneagent.eval.device.RAW_QUERY
import dev.phoneagent.eval.device.Reverse
import dev.phoneagent.eval.device.ReverseList
import dev.phoneagent.eval.device.ReverseRemove
import dev.phoneagent.eval.device.SettingsGet
import dev.phoneagent.eval.device.SettingsPut
import dev.phoneagent.eval.device.Sha256Sum
import dev.phoneagent.eval.device.ShutdownHooks
import dev.phoneagent.eval.device.StartComputerPage
import dev.phoneagent.eval.device.TaskDevice
import dev.phoneagent.eval.device.ToolServer
import dev.phoneagent.eval.device.ToolServerPair
import dev.phoneagent.eval.device.ToolServerStatus
import dev.phoneagent.eval.device.ToolServerUnpair
import dev.phoneagent.eval.device.appsTask
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.mcp.McpException
import dev.phoneagent.eval.mcp.Secret
import dev.phoneagent.eval.remote.BuildMismatchException
import dev.phoneagent.eval.task.Namespace
import dev.phoneagent.eval.task.SettingKey
import dev.phoneagent.eval.task.SettingStep
import dev.phoneagent.eval.task.StepChoice
import dev.phoneagent.eval.task.TEST_DEVICE
import dev.phoneagent.eval.task.TRACKED_SETTINGS
import dev.phoneagent.eval.task.Task
import dev.phoneagent.eval.web.FakeWebServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.readText

/** What a live batch keeps for the next, and how it is put back however the batch ends. */
@Timeout(120)
internal class LiveRunTeardownTest : LiveRunBench() {
    @Test
    fun `what the batch changes is kept before it changes, with the baseline before the first run, then dropped`() {
        ready(runs = 1)
        var atFirstPut: Map<SettingKey, String?>? = null
        adb.effect(line(SettingsPut(ANIMATIONS.first(), "0"))) { atFirstPut = journal().left()?.settings }
        var atRun: Map<SettingKey, String?>? = null
        val end =
            runBlocking {
                live().run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                    BatchRunners(
                        mapOf(RunMode.A to ModeRunner { _, _ -> RunOutcome(record(RunMode.A, wallMs = 5), null) }),
                        {},
                    ) { atRun = journal().left()?.settings }
                }
            }
        assertEquals(null, end.batch.stop, end.toString())
        val originals = ANIMATIONS.associateWith { "1.0" } + listOf(STAY_ON, ENABLED, A11Y_ON).associateWith { "" }
        assertEquals(originals, atFirstPut)
        assertEquals(TRACKED_SETTINGS.associateWith { "" } + originals, atRun)
        assertEquals(null, journal().left())
    }

    @Test
    fun `a teardown with problems leaves what was kept, and the next batch on the device puts it back first`() {
        ready(runs = 1, UNPAIR to listOf(bundle("result=storage")))
        run(BOTH.take(1))
        val kept = journal().left()?.settings
        assertEquals(ANIMATIONS.associateWith { "1.0" }, kept?.filterKeys { it in ANIMATIONS })
        ready(runs = 1, A11Y to listOf(UNBOUND) + List(3) { BOUND } + UNBOUND)
        val end = run(BOTH.take(1))
        assertEquals(LiveEnd(BatchEnd(BOTH.take(1), emptyList(), null), emptyList(), FINGERPRINT), end)
        val checked = adb.lines.indexOf(line(ListPackages))
        val putBack = ANIMATIONS.map { adb.lines.indexOf(line(SettingsPut(it, "1.0"))) } + adb.lines.indexOf(CLEAR)
        assertTrue(putBack.all { it in 0 until checked }, adb.lines.toString())
        assertTrue(line(PidofHelper) !in adb.lines.take(checked), adb.lines.toString())
        val log = writer.root.resolve(HARNESS_LOG).readText()
        assertTrue("put back what the last batch on this device changed and did not tear down" in log, log)
        assertEquals(null, journal().left())
    }

    @Test
    fun `a device the last batch left that cannot be put back is refused before anything, and what was kept stays`() {
        journal().keep(leftBehind(FONT to "1.0"))
        ready(runs = 0, A11Y to listOf(UNBOUND))
        val put = SettingsPut(FONT, "1.0")
        adb.answer(line(put), out("", exit = 1, stderr = "boom"))
        val end = run(BOTH)
        val stop =
            "the device could not be checked: the last batch on this device was not torn down, and putting back " +
                "what it changed left: putting back $FONT: ${put.line} exited 1: boom; it stays kept in " +
                "${journal().file} for the next batch: put back by hand what is left (remove a port mapping " +
                "listed otherwise, if it is not another tool's), or delete that file once the device is known " +
                "to be as it was"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
        assertTrue(adb.lines.none { it.startsWith("install") }, adb.lines.toString())
        assertTrue(line(ListPackages) !in adb.lines, adb.lines.toString())
        assertEquals(leftBehind(FONT to "1.0"), journal().left()?.settings)
    }

    @Test
    fun `a second batch on the device while the first runs reaches nothing on it, and leaves the first's journal`() {
        ready(runs = 1)
        var second: LiveEnd? = null
        var secondLines: List<String>? = null
        var keptDuringFirst: Boolean? = null
        val first =
            runOnce(task("t")) { _, _ ->
                val from = adb.lines.size
                second = run(BOTH.take(1))
                secondLines = adb.lines.drop(from)
                keptDuringFirst = journal().left() != null
                RunOutcome(record(RunMode.A, wallMs = 5), null)
            }
        assertEquals(emptyList<String>(), secondLines, "the second batch reached the first's device")
        val stop = second?.batch?.stop.orEmpty()
        assertTrue(stop.startsWith("another batch is running on this device: it holds "), second.toString())
        assertEquals(true, keptDuringFirst, "the second batch dropped the first's journal")
        assertEquals(emptyList<String>(), first.teardown, first.toString())
        assertEquals(null, first.batch.stop, first.toString())
        assertEquals(null, journal().left(), "the first batch tore down as usual")
    }

    @Test
    fun `a batch on a device whose lock is held reaches nothing on it and leaves what was kept`() {
        journal().keep(leftBehind(FONT to "1.0"))
        ready(runs = 1)
        val held = checkNotNull(journal().lock()) { "the device's lock is taken" }
        val end = held.use { run(BOTH) }
        val stop = "another batch is running on this device: it holds ${journal().lockFile}"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
        assertEquals(emptyList<String>(), adb.lines)
        assertEquals(leftBehind(FONT to "1.0"), journal().left()?.settings)
        assertEquals(true, journal().lock()?.use { true }, "the lock is released once its batch ended")
    }

    @Test
    fun `a batch is not kept off its device by the lock another device's batch holds`() {
        ready(runs = 1)
        val held = checkNotNull(BatchJournal(runs, "emulator-5556").lock()) { "the other device's lock is taken" }
        val end = held.use { run(BOTH.take(1)) }
        assertEquals(null, end.batch.stop, end.toString())
        assertEquals(emptyList<String>(), end.teardown, end.toString())
    }

    @Test
    fun `a journal whose shape is not a stage of a batch stops the batch before any adb command`() {
        journal().keep(emptyMap())
        ready(runs = 0)
        val refused = assertThrows<HarnessException> { run(BOTH) }
        assertTrue("its settings are not those of a stage of a batch" in refused.message.orEmpty(), refused.message)
        assertEquals(emptyList<String>(), adb.lines)
    }

    @Test
    fun `a JVM that shuts down mid-batch has its hook tear the device down once, and the batch finds it done`() {
        ready(runs = 1)
        var atHook = emptyList<String>()
        val end =
            runBlocking {
                live().run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                    val shutdown =
                        ModeRunner { _, _ ->
                            hooksAdded.single().invoke()
                            atHook = adb.lines.toList()
                            RunOutcome(record(RunMode.A, wallMs = 5), null)
                        }
                    BatchRunners(mapOf(RunMode.A to shutdown), {}) {}
                }
            }
        assertTrue(UNPAIR in atHook && CLEAR in atHook && line(ForwardRemove(PORT)) in atHook, atHook.toString())
        assertEquals(1, adb.lines.count { it == UNPAIR }, adb.lines.toString())
        assertEquals(1, adb.lines.count { it == CLEAR }, adb.lines.toString())
        val problem = "the JVM's shutdown hook ran the teardown, whose problems are not known here"
        assertEquals(problem, end.teardown.first(), end.toString())
        assertTrue(
            end.teardown
                .drop(1)
                .single()
                .startsWith("the reset after t left: "),
            end.toString(),
        )
        assertTrue("is not run: the batch is being torn down" in end.batch.stop.orEmpty(), end.toString())
        assertEquals(1, hooksClosed)
        assertTrue(journal().left() != null)
    }

    @Test
    fun `a shutdown mid-preparation lets the command in flight end, then only the teardown reaches the device`() {
        ready(runs = 0)
        var hook: Thread? = null
        var forwarded = false
        adb.state(line(ForwardList)) { out(if (forwarded) "$SERIAL tcp:$PORT tcp:$PORT\n" else "") }
        var closedInFlight = false
        adb.effect(line(Forward(PORT))) {
            forwarded = true
            hook = thread { hooksAdded.single().invoke() }
            val until = System.nanoTime() + CLOSE_WAIT_NANOS
            while (!gate.isClosed && System.nanoTime() < until) Thread.sleep(1)
            closedInFlight = gate.isClosed
        }
        val end = run(BOTH.take(1))
        hook?.join()
        assertTrue(closedInFlight, "the hook did not close the adb while the forward ran")
        val after = adb.lines.drop(adb.lines.indexOf(line(Forward(PORT))) + 1)
        assertTrue(ENABLE !in adb.lines && line(KeyEvent(Key.WAKEUP)) !in after, adb.lines.toString())
        assertTrue(line(ForwardRemove(PORT)) in after && CLEAR in after, adb.lines.toString())
        assertTrue("is not run: the batch is being torn down" in end.batch.stop.orEmpty(), end.toString())
    }

    @Test
    fun `each port mapping is kept before it is made`() {
        ready(runs = 1)
        val atForward = mutableListOf<List<PortMapping>?>()
        adb.effect(line(Forward(PORT))) { atForward += journal().left()?.mappings }
        run(BOTH.take(1))
        val reversed = listOf(GATEWAY, web.address.port).map { PortMapping(PortMapping.Direction.REVERSE, it) }
        assertEquals(listOf(reversed + PortMapping(PortMapping.Direction.FORWARD, PORT)), atForward)
    }

    @Test
    fun `a forward the last batch could not remove is removed by the next before it maps its own`() {
        ready(runs = 1)
        adb.answer(line(ForwardRemove(PORT)), out("", exit = 1, stderr = "device offline"))
        val first = run(BOTH.take(1))
        assertTrue(first.teardown.any { it.startsWith("removing the forward of $PORT") }, first.toString())
        ready(runs = 1, A11Y to listOf(UNBOUND) + List(3) { BOUND } + UNBOUND)
        var mapped = true
        adb.state(line(ForwardList)) { out(if (mapped) "$SERIAL tcp:$PORT tcp:$PORT\n" else "") }
        adb.effect(line(ForwardRemove(PORT))) { mapped = false }
        val second = run(BOTH.take(1))
        assertEquals(null, second.batch.stop, second.toString())
        val removed = adb.lines.indexOf(line(ForwardRemove(PORT)))
        assertTrue(removed in 0 until adb.lines.indexOf(line(ListPackages)), adb.lines.toString())
        assertEquals(null, journal().left())
    }

    @Test
    fun `a mapping the last batch made that is listed otherwise is left, and the device is refused`() {
        val listings =
            mapOf(
                "to another port" to "$SERIAL tcp:$PORT tcp:9999\n",
                "on another device" to "emulator-5556 tcp:$PORT tcp:$PORT\n",
                "twice" to "$SERIAL tcp:$PORT tcp:$PORT\n$SERIAL tcp:$PORT tcp:$PORT\n",
            )
        val outcomes =
            listings.mapValues { (_, listed) ->
                journal().keep(leftBehind(FONT to "1.0"), listOf(PortMapping(PortMapping.Direction.FORWARD, PORT)))
                ready(runs = 0, A11Y to listOf(UNBOUND))
                adb.answer(line(ForwardList), listed)
                val end = run(BOTH)
                val refused = "the computer's port $PORT forwarded is mapped otherwise than the last batch made it"
                val removed = line(ForwardRemove(PORT)) in adb.lines
                listOf(refused in end.batch.stop.orEmpty(), removed, journal().left() != null)
            }
        assertEquals(listings.mapValues { listOf(true, false, true) }, outcomes)
    }

    @Test
    fun `a reverse the last batch made that is still listed as it made it is removed, and one not listed is gone`() {
        journal().keep(
            leftBehind(FONT to "1.0"),
            listOf(GATEWAY, 4000).map { PortMapping(PortMapping.Direction.REVERSE, it) },
        )
        ready(runs = 0, A11Y to listOf(UNBOUND))
        adb.answer(line(ReverseList), "UsbFfs tcp:$GATEWAY tcp:$GATEWAY\n")
        run(BOTH)
        val checked = adb.lines.indexOf(line(ListPackages))
        assertTrue(line(ReverseRemove(GATEWAY)) in adb.lines.take(checked), adb.lines.toString())
        assertTrue(line(ReverseRemove(4000)) !in adb.lines, adb.lines.toString())
    }

    @Test
    fun `the hook is registered once the preparation may begin, and unregistered once the batch tore down`() {
        ready(runs = 0, SDK to listOf("35\n"))
        run(BOTH)
        assertEquals(0 to 0, hooksAdded.size to hooksClosed)
        ready(runs = 2)
        val end = run(BOTH)
        assertEquals(emptyList<String>(), end.teardown)
        assertEquals(1 to 1, hooksAdded.size to hooksClosed)
    }

    /** A batch of one run of [task] in mode A by [runner]. */
    private fun runOnce(
        task: Task,
        runner: ModeRunner,
    ): LiveEnd =
        runBlocking {
            live().run(APK, APK_SHA256, DIGEST, listOf(PlannedRun(task, RunMode.A, 1))) {
                BatchRunners(mapOf(RunMode.A to runner), {}) {}
            }
        }

    /** [FONT] on the device, 1.0 until the task's setup puts 1.3, and back once 1.0 is put when [putBack]. */
    private fun font(putBack: Boolean) {
        var font = "1.0"
        adb.state(line(SettingsGet(FONT))) { out("$font\n") }
        adb.effect(line(SettingsPut(FONT, "1.3"))) { font = "1.3" }
        if (putBack) {
            adb.effect(line(SettingsPut(FONT, "1.0"))) { font = "1.0" }
        } else {
            adb.answer(line(SettingsPut(FONT, "1.0")), out("", exit = 1, stderr = "unavailable"))
        }
    }

    @Test
    fun `a run that throws other than as a device step after its setup is reset, and the failure is thrown`() {
        ready(runs = 1)
        font(putBack = true)
        val failure = HarnessException("a blob of the run's log holds a secret")
        val thrown = assertThrows<HarnessException> { runOnce(FONT_TASK, { _, _ -> throw failure }) }
        assertEquals(failure, thrown)
        val setUp = adb.lines.indexOf(line(SettingsPut(FONT, "1.3")))
        assertTrue(setUp >= 0, adb.lines.toString())
        assertTrue(line(SettingsPut(FONT, "1.0")) in adb.lines.drop(setUp + 1), adb.lines.toString())
        assertEquals(null, journal().left(), "the reset put the device back, and the teardown left nothing")
    }

    /** The task's setup throws [failure], not a device step's, once it put [FONT] at 1.3: as its snapshot is read. */
    private fun setupThrows(failure: Exception) {
        var thrown = false
        adb.effect(line(DumpsysAlarm)) {
            if (!thrown && line(SettingsPut(FONT, "1.3")) in adb.lines) {
                thrown = true
                throw failure
            }
        }
    }

    @Test
    fun `a setup that throws other than as a device step halfway is reset, and the failure is thrown`() {
        ready(runs = 1)
        font(putBack = true)
        val failure = IllegalStateException("not a device step")
        setupThrows(failure)
        val thrown = assertThrows<IllegalStateException> { runOnce(FONT_TASK, { _, _ -> error("never runs") }) }
        assertSame(failure, thrown)
        val setUp = adb.lines.indexOf(line(SettingsPut(FONT, "1.3")))
        assertTrue(setUp >= 0, adb.lines.toString())
        assertTrue(line(SettingsPut(FONT, "1.0")) in adb.lines.drop(setUp + 1), adb.lines.toString())
        assertEquals(null, journal().left(), "the reset put the device back, and the teardown left nothing")
    }

    @Test
    fun `a setup that throws other than as a device step, its reset failing, keeps the baseline`() {
        ready(runs = 1)
        font(putBack = false)
        val failure = IllegalStateException("not a device step")
        setupThrows(failure)
        val thrown = assertThrows<IllegalStateException> { runOnce(FONT_TASK, { _, _ -> error("never runs") }) }
        assertSame(failure, thrown)
        assertEquals("1.0", journal().left()?.settings?.get(FONT))
        val log = writer.root.resolve(HARNESS_LOG).readText()
        assertTrue("teardown: the reset after t left: setting back $FONT" in log, log)
    }

    @Test
    fun `a run that throws and whose reset fails keeps the baseline for the next batch, and the failure is thrown`() {
        ready(runs = 1)
        font(putBack = false)
        val failure = HarnessException("the run directory cannot be written")
        val thrown = assertThrows<HarnessException> { runOnce(FONT_TASK, { _, _ -> throw failure }) }
        assertEquals(failure, thrown)
        assertEquals("1.0", journal().left()?.settings?.get(FONT))
        val log = writer.root.resolve(HARNESS_LOG).readText()
        assertTrue("teardown: the reset after t left: setting back $FONT" in log, log)
    }

    @Test
    fun `a reset that fails keeps the baseline for the next batch, and is a problem of the teardown`() {
        ready(runs = 1)
        var font = "1.0"
        adb.state(line(SettingsGet(FONT))) { out("$font\n") }
        adb.answer(line(SettingsPut(FONT, "1.0")), out("", exit = 1, stderr = "unavailable"))
        val end =
            runOnce(task("t")) { _, _ ->
                font = "1.3"
                RunOutcome(record(RunMode.A, wallMs = 5), null)
            }
        assertTrue(
            end.batch.stop
                .orEmpty()
                .contains("the reset left"),
            end.toString(),
        )
        assertEquals("1.0", journal().left()?.settings?.get(FONT))
        val problem = "the reset after t left: setting back $FONT"
        assertEquals(1, end.teardown.count { it.startsWith(problem) }, end.toString())
    }

    @Test
    fun `a harness log that fails while the server stops cuts no step of the teardown, and is told at its end`() {
        ready(runs = 1)
        lateinit var logged: LoggedAdb
        adb.effect(DISABLE) {
            val log = writer.root.resolve(HARNESS_LOG)
            Files.delete(log)
            Files.createDirectory(log)
        }
        val live = live(Adb { logged.run(it) }) { logged.unlogged }
        logged = LoggedAdb(adb, writer)
        val end =
            assertDoesNotThrow<LiveEnd> {
                runBlocking {
                    live.run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                        val runner = ModeRunner { _, _ -> RunOutcome(record(RunMode.A, wallMs = 5), null) }
                        BatchRunners(mapOf(RunMode.A to runner), {}) {}
                    }
                }
            }
        val after = adb.lines.drop(adb.lines.indexOf(DISABLE))
        assertTrue(line(ForwardRemove(PORT)) in after && CLEAR in after, adb.lines.toString())
        assertTrue(end.teardown.single().startsWith("the harness log missed"), end.toString())
        assertEquals(null, journal().left(), "the device was put back; only the log missed lines")
    }

    /** A live batch whose harness log stops taking lines once the server is disabled, the forward left mapped. */
    private fun liveWithFailingLog(): LiveRun {
        lateinit var logged: LoggedAdb
        adb.effect(DISABLE) {
            val log = writer.root.resolve(HARNESS_LOG)
            Files.delete(log)
            Files.createDirectory(log)
        }
        adb.answer(line(ForwardRemove(PORT)), out("", exit = 1, stderr = "device offline"))
        val live = live(Adb { logged.run(it) }) { logged.unlogged }
        logged = LoggedAdb(adb, writer)
        return live
    }

    @Test
    fun `a teardown problem and a harness log that fails are both told at the batch's end, and nothing is thrown`() {
        ready(runs = 1)
        val live = liveWithFailingLog()
        val end =
            assertDoesNotThrow<LiveEnd> {
                runBlocking {
                    live.run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                        val runner = ModeRunner { _, _ -> RunOutcome(record(RunMode.A, wallMs = 5), null) }
                        BatchRunners(mapOf(RunMode.A to runner), {}) {}
                    }
                }
            }
        assertTrue(CLEAR in adb.lines.drop(adb.lines.indexOf(DISABLE)), adb.lines.toString())
        assertTrue(end.teardown.first().startsWith("removing the forward of $PORT"), end.toString())
        val missed = end.teardown.last()
        assertTrue(missed.startsWith("the harness log missed") && "; and 1 teardown lines" in missed, missed)
        assertEquals(2, end.teardown.size, end.toString())
        assertTrue(journal().left() != null, "the forward was not removed: what was kept stays")
    }

    @Test
    fun `a run that throws, then a teardown problem and a harness log that fails, throws the run's failure`() {
        ready(runs = 1)
        val live = liveWithFailingLog()
        val failure = IllegalStateException("the runner broke")
        val thrown =
            assertThrows<IllegalStateException> {
                runBlocking {
                    live.run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                        BatchRunners(mapOf(RunMode.A to ModeRunner { _, _ -> throw failure }), {}) {}
                    }
                }
            }
        assertSame(failure, thrown)
        assertTrue(journal().left() != null, "the forward was not removed: what was kept stays")
    }

    @Test
    fun `a run that throws, then a teardown that throws, throws the run's failure with the teardown's attached`() {
        ready(runs = 1)
        val broke = IllegalStateException("the transport broke")
        val live = live(Adb { if (line(it) == DISABLE) throw broke else adb.run(it) })
        val failure = IllegalStateException("the runner broke")
        val thrown =
            assertThrows<IllegalStateException> {
                runBlocking {
                    live.run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                        BatchRunners(mapOf(RunMode.A to ModeRunner { _, _ -> throw failure }), {}) {}
                    }
                }
            }
        assertSame(failure, thrown)
        assertEquals(listOf(broke), thrown.suppressed.toList())
    }

    @Test
    fun `a cancelled batch, then a teardown that throws, ends as cancelled with the teardown's failure attached`() {
        ready(runs = 1)
        val broke = IllegalStateException("the transport broke")
        val live = live(Adb { if (line(it) == DISABLE) throw broke else adb.run(it) })
        val cancelled = CancellationException("the batch was cancelled")
        val thrown =
            assertThrows<CancellationException> {
                runBlocking {
                    live.run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                        BatchRunners(mapOf(RunMode.A to ModeRunner { _, _ -> throw cancelled }), {}) {}
                    }
                }
            }
        assertSame(cancelled, thrown)
        assertEquals(listOf(broke), thrown.suppressed.toList())
    }

    @Test
    fun `a run that throws still tears the device down`() {
        ready(runs = 1)
        val failing =
            assertThrows<IllegalStateException> {
                runBlocking {
                    live().run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                        BatchRunners(mapOf(RunMode.A to ModeRunner { _, _ -> error("the runner broke") }), {}) {}
                    }
                }
            }
        assertEquals("the runner broke", failing.message)
        assertTrue(UNPAIR in adb.lines && CLEAR in adb.lines, adb.lines.toString())
    }

    private companion object {
        /** How long a command in flight waits for the hook to close the adb before the cell gives up. */
        const val CLOSE_WAIT_NANOS = 10_000_000_000L
    }
}
