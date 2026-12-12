package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.BatchDevice
import dev.phoneagent.eval.device.ClearOwnApp
import dev.phoneagent.eval.device.ContentReadStatus
import dev.phoneagent.eval.device.ContentWriteStdin
import dev.phoneagent.eval.device.DebugToolServerDisable
import dev.phoneagent.eval.device.DebugToolServerEnable
import dev.phoneagent.eval.device.DumpsysAccessibility
import dev.phoneagent.eval.device.DumpsysWindowFocus
import dev.phoneagent.eval.device.FakeAdb
import dev.phoneagent.eval.device.Forward
import dev.phoneagent.eval.device.ForwardList
import dev.phoneagent.eval.device.ForwardRemove
import dev.phoneagent.eval.device.Getprop
import dev.phoneagent.eval.device.Install
import dev.phoneagent.eval.device.Key
import dev.phoneagent.eval.device.KeyEvent
import dev.phoneagent.eval.device.ListPackages
import dev.phoneagent.eval.device.OwnApkPath
import dev.phoneagent.eval.device.PidofHelper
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

/** A live batch from the device check to the teardown, around its runs. */
class LiveRunTest {
    @TempDir
    lateinit var runs: Path

    private var adb = FakeAdb()
    private val web = FakeWebServer.start(0) { 1L }
    private var budget = RequestBudget(LIMIT)
    private val ran = mutableListOf<String>()
    private var runnersPort: Int? = null
    private lateinit var writer: RunWriter
    private var runId = 0

    @AfterEach
    fun close() = web.close()

    private var withGateway = true

    private fun live(
        transport: Adb = adb,
        unlogged: () -> String? = { null },
    ): LiveRun {
        writer = RunWriter.create(runs, "20261122T010203Z-a1b2c${runId++}", Redaction(listOf(Secret("never-written"))))
        val config = LiveConfig.of(mapOf("PA_EVAL_API_KEY" to "k"), mapOf("eval.maxRequests" to "$LIMIT"))
        val phone =
            LivePhone(
                transport,
                BatchDevice(transport, TEST_DEVICE) {},
                ToolServer(transport) {},
                PhoneModelConfig(transport) {},
                unlogged,
            ) { task -> TaskDevice(transport, task, TEST_DEVICE, { Path.of("/nowhere", it) }) }
        val gateway = if (withGateway) BatchGateway(config, budget) else null
        return LiveRun(phone, gateway, writer, web, BatchGuards(journal(), hooks)) { NONCE }
    }

    private fun journal() = BatchJournal(runs, SERIAL)

    private val hooksAdded = mutableListOf<() -> Unit>()
    private var hooksClosed = 0
    private val hooks =
        ShutdownHooks { hook ->
            hooksAdded += hook
            AutoCloseable { hooksClosed++ }
        }

    private val builds = mutableListOf<String>()
    private var build = BuildCheck { builds += "checked at ${adb.lines.size}" }

    private fun run(plan: List<PlannedRun>): LiveEnd =
        runBlocking {
            live().run(APK, APK_SHA256, DIGEST, plan) { port ->
                runnersPort = port
                val modes =
                    RunMode.entries.associateWith { mode ->
                        ModeRunner { task, _ ->
                            ran += "${task.id}@$mode"
                            RunOutcome(record(mode, wallMs = 5), null)
                        }
                    }
                BatchRunners(modes, build) {}
            }
        }

    /**
     * A new device that passes every step of a batch of [runs] runs: the service bound from the
     * check to the last run, then unbound for the teardown. A line of [given] gets its outputs
     * instead.
     */
    private fun ready(
        runs: Int,
        vararg given: Pair<String, List<String>>,
    ) {
        adb = FakeAdb()
        val instead = given.toMap()

        fun answer(
            line: String,
            vararg outputs: String,
        ) = adb.answer(line, *(instead[line] ?: outputs.asList()).map(::out).toTypedArray())
        val packages = (TEST_DEVICE.apps.values + TEST_DEVICE.launcher).joinToString("") { "package:$it\n" }
        answer(line(ListPackages), packages)
        answer(SDK, "${TEST_DEVICE.sdk}\n")
        answer(line(Getprop("ro.build.fingerprint")), "$FINGERPRINT\n")
        answer(A11Y, *Array(2 + runs) { BOUND }, UNBOUND)
        for (key in ANIMATIONS) answer(line(SettingsGet(key)), "1.0\n", "0\n")
        answer(line(DumpsysWindowFocus), "  mCurrentFocus=Window{1 u0 ${TEST_DEVICE.launcher}/.Launcher}\n")
        answer(RAW_QUERY, "No result found.\n")
        answer(line(Install(APK)), "Success\n")
        answer(line(OwnApkPath), "package:$INSTALLED\n")
        answer(line(Sha256Sum(INSTALLED)), "$APK_SHA256  $INSTALLED\n")
        answer(STATUS, status("off"), status("listening", serving = true))
        for (step in listOf(ENABLE, PAIR, UNPAIR, DISABLE)) answer(step, OK)
        answer(line(ContentReadStatus), """{"state":"passed","nonce":"$NONCE","retries":0}""")
        adb.answer(line(PidofHelper), out("", exit = 1))
    }

    @Test
    fun `a batch is checked, prepared with the server's port, set up, run, and torn down in that order`() {
        ready(runs = 2)
        val end = run(BOTH)
        assertEquals(LiveEnd(BatchEnd(BOTH, emptyList(), null), emptyList(), FINGERPRINT), end)
        assertEquals(listOf("t@A", "t@B"), ran)
        assertEquals(PORT, runnersPort)
        val order =
            listOf(
                line(ListPackages),
                line(Install(APK)),
                STATUS,
                line(SettingsGet(ANIMATIONS.first())),
                line(Reverse(GATEWAY)),
                line(Reverse(web.address.port)),
                line(Forward(PORT)),
                ENABLE,
                PAIR,
                line(Getprop("ro.build.fingerprint")),
                CONFIG_WRITE,
                UNPAIR,
                DISABLE,
                line(ForwardRemove(PORT)),
                CLEAR,
            )
        val at = order.map { adb.lines.indexOf(it) }
        assertTrue(at.none { it < 0 } && at == at.sorted(), "${order.zip(at)}")
        assertEquals(listOf("checked at ${adb.lines.indexOf(CONFIG_WRITE)}"), builds)
        assertTrue(adb.lines.indexOf(line(Sha256Sum(INSTALLED))) < adb.lines.indexOf(STATUS), adb.lines.toString())
        assertEquals(1, adb.stdins.size)
        assertEquals(TEST_AND_SAVE_REQUESTS, budget.spent)
    }

    @Test
    fun `a server that opens this app's page to serve is left at home, still serving, before the first run`() {
        ready(runs = 1, ENABLE to listOf(bundle("result=ok", "needs_ui=true")))
        val home = "  mCurrentFocus=Window{1 u0 ${TEST_DEVICE.launcher}/.Launcher}\n"
        var focused = home
        adb.state(line(DumpsysWindowFocus)) { out(focused) }
        adb.effect(line(StartComputerPage)) { focused = "  mCurrentFocus=Window{1 u0 dev.phoneagent/.MainActivity}\n" }
        adb.effect(HOME) { focused = home }
        val end = run(BOTH.take(1))
        assertEquals(listOf("t@A"), ran, end.toString())
        val page = adb.lines.indexOf(line(StartComputerPage))
        val after = adb.lines.drop(page + 1)
        assertEquals(listOf(PAIR, STATUS, HOME, line(DumpsysWindowFocus), STATUS), after.take(5), adb.lines.toString())
    }

    @Test
    fun `a server that stops serving once the device is home stops the setup`() {
        ready(runs = 1, STATUS to listOf(status("off"), status("listening", serving = true), status("paused")))
        val end = run(BOTH.take(1))
        val stop = "the batch could not be set up: the tool server did not listen in time; its state was paused"
        assertEquals(stop, end.batch.stop)
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `a batch of mode B runs only is checked to be this checkout's build too, before the phone's model is set`() {
        ready(runs = 1)
        val end = run(BOTH.drop(1))
        assertEquals(listOf("t@B"), ran, end.toString())
        assertEquals(listOf("checked at ${adb.lines.indexOf(CONFIG_WRITE)}"), builds)
    }

    @Test
    fun `a phone of another build, or one that does not answer, stops the batch before the gateway is asked`() {
        val failures =
            listOf(
                BuildMismatchException("the phone's tool task_run is not this checkout's"),
                McpException("refused\nnow"),
            )
        val stops =
            listOf(
                "the phone is not this checkout's build: the phone's tool task_run is not this checkout's",
                "the phone is not this checkout's build: the phone's tool server failed: refused now",
            )
        for ((failure, stop) in failures.zip(stops)) {
            ready(runs = 0)
            build = BuildCheck { throw failure }
            val end = run(BOTH)
            assertEquals(BatchEnd(emptyList(), BOTH, stop), end.batch)
            assertEquals(emptyList<String>(), ran)
            assertTrue(CONFIG_WRITE !in adb.lines && CLEAR in adb.lines, adb.lines.toString())
            assertEquals(0, budget.spent)
        }
    }

    @Test
    fun `an installed APK other than the one given stops the batch before anything changes`() {
        ready(runs = 0, line(Sha256Sum(INSTALLED)) to listOf("${"0".repeat(64)}  $INSTALLED\n"))
        val end = run(BOTH)
        val stop = "the device could not be checked: the installed APK's SHA-256 is ${"0".repeat(
            64,
        )}, not $APK_SHA256 as $APK's"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
        assertTrue(adb.lines.none { "'put'" in it }, adb.lines.toString())
        assertEquals(emptyList<String>(), builds)
    }

    @Test
    fun `a batch with no mode B run leaves the phone's model alone`() {
        ready(runs = 1)
        val end = run(BOTH.take(1))
        assertEquals(BatchEnd(BOTH.take(1), emptyList(), null), end.batch)
        assertTrue(CONFIG_WRITE !in adb.lines)
        assertEquals(0, budget.spent)
    }

    @Test
    fun `a batch without the gateway reverses only the fake server's port and runs with no budget`() {
        withGateway = false
        ready(runs = 2)
        val end = run(BOTH.take(1) + BOTH.take(1).map { it.copy(n = 2) })
        assertEquals(2, end.batch.ran.size, end.toString())
        assertEquals(null, end.batch.stop)
        assertTrue(line(Reverse(web.address.port)) in adb.lines, adb.lines.toString())
        assertTrue(line(Reverse(GATEWAY)) !in adb.lines, adb.lines.toString())
        assertTrue(CONFIG_WRITE !in adb.lines)
    }

    @Test
    fun `a mode B run without the gateway stops the setup before the phone's model is touched`() {
        withGateway = false
        ready(runs = 0)
        val end = run(BOTH)
        assertEquals("the batch could not be set up: a mode B run needs the model gateway", end.batch.stop)
        assertEquals(0, adb.stdins.size)
        assertTrue(CLEAR in adb.lines)
    }

    @Test
    fun `a device that fails its check is left unchanged, and nothing runs`() {
        ready(runs = 2, SDK to listOf("35\n"))
        val end = run(BOTH)
        val stop = "the device could not be checked: the device's SDK is 35, not 36 as ${TEST_DEVICE.id} says"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
        assertTrue(adb.lines.none { "'put'" in it || it.startsWith("install") }, adb.lines.toString())
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `a server with no port fails the check before anything changes`() {
        ready(runs = 2, STATUS to listOf(bundle("state=settings_broken", "paired=false")))
        val end = run(BOTH)
        assertEquals("the device could not be checked: the tool server's port cannot be read", end.batch.stop)
        assertTrue(adb.lines.none { "'put'" in it }, adb.lines.toString())
    }

    @Test
    fun `a setup that fails after the preparation began runs nothing, and the device is torn down`() {
        val cases =
            listOf(
                status("port_taken") to "another app holds the tool server's port $PORT",
                status("listening", serving = true, port = PORT + 1) to
                    "the tool server listens on ${PORT + 1}, not on $PORT as forwarded",
            )
        for ((listening, problem) in cases) {
            ready(runs = 0, STATUS to listOf(status("off"), listening))
            val end = run(BOTH)
            assertEquals(BatchEnd(emptyList(), BOTH, "the batch could not be set up: $problem"), end.batch)
            assertTrue(UNPAIR in adb.lines && CLEAR in adb.lines, adb.lines.toString())
        }
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `a budget that cannot pay for the phone's test and save stops the setup before the request`() {
        budget = RequestBudget(TEST_AND_SAVE_REQUESTS - 1)
        ready(runs = 0)
        val end = run(BOTH)
        val stop =
            "the batch could not be set up: the batch's request budget (${TEST_AND_SAVE_REQUESTS - 1} left) " +
                "does not cover the phone's test and save ($TEST_AND_SAVE_REQUESTS)"
        assertEquals(stop, end.batch.stop)
        assertEquals(0, adb.stdins.size)
        assertEquals(0, budget.spent)
        assertTrue(CLEAR in adb.lines)
    }

    @Test
    fun `the teardown's problems are returned and logged`() {
        ready(runs = 2, UNPAIR to listOf(bundle("result=storage")))
        val end = run(BOTH)
        val problem = "unpairing the tool server: the tool server's unpair answered storage"
        assertEquals(listOf(problem), end.teardown)
        assertEquals("teardown: $problem\n", writer.root.resolve(HARNESS_LOG).readText())
    }

    @Test
    fun `a preparation that fails halfway undoes only what it changed, and the server it did not start is left`() {
        ready(runs = 0)
        adb.answer(line(Reverse(web.address.port)), out("", exit = 1, stderr = "error: closed"))
        val end = run(BOTH)
        val port = web.address.port
        val stop = "the batch could not be set up: adb reverse --no-rebind tcp:$port tcp:$port exited 1: error: closed"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
        val undone = adb.lines.filter { "--remove" in it || it in listOf(UNPAIR, DISABLE) }
        assertEquals(listOf("reverse --remove tcp:$GATEWAY"), undone)
        assertTrue(CLEAR in adb.lines, adb.lines.toString())
        assertTrue(ANIMATIONS.all { line(SettingsPut(it, "1.0")) in adb.lines }, adb.lines.toString())
    }

    @Test
    fun `what adb printed reaches the stop and the teardown as its first line, redacted`() {
        ready(runs = 0)
        val port = web.address.port
        val printed = "\n  error: never-written\nnever-written, again\n"
        adb.state(line(Reverse(port))) { out("", exit = 1, stderr = printed) }
        adb.state(line(ReverseRemove(GATEWAY))) { out("", exit = 1, stderr = "never-written gone\nsecond") }
        val end = run(BOTH)
        val stop =
            "the batch could not be set up: adb reverse --no-rebind tcp:$port tcp:$port exited 1: error: {{secret:1}}"
        assertEquals(stop, end.batch.stop)
        val left =
            "removing the reverse of $GATEWAY: adb reverse --remove tcp:$GATEWAY exited 1: {{secret:1}} gone"
        assertEquals(listOf(left), end.teardown)
        ready(runs = 0)
        adb.state(SDK) { out("", exit = 1, stderr = "never-written\nmore") }
        assertEquals("the device could not be checked: adb $SDK exited 1: {{secret:1}}", run(BOTH).batch.stop)
    }

    @Test
    fun `ports are mapped without taking any over, and a preparation that fails before mapping removes none`() {
        ready(runs = 1)
        run(BOTH.take(1))
        val mapped = adb.lines.filter { it.startsWith("reverse tcp") || it.startsWith("forward tcp") }
        assertEquals(emptyList<String>(), mapped)
        assertTrue(line(ReverseList) in adb.lines && line(ForwardList) in adb.lines, adb.lines.toString())
        ready(runs = 1)
        adb.answer(line(SettingsPut(ANIMATIONS.first(), "0")), out("", exit = 1, stderr = "boom"))
        val end = run(BOTH.take(1))
        assertTrue(
            end.batch.stop
                .orEmpty()
                .endsWith("exited 1: boom"),
            end.batch.stop,
        )
        assertEquals(emptyList<String>(), adb.lines.filter { it.startsWith("reverse") || it.startsWith("forward") })
    }

    @Test
    fun `a preparation that fails other than as a device step still tears down, and the failure is thrown as it was`() {
        ready(runs = 0)
        val failure = HarnessException("the harness log cannot be written")
        val script = adb
        val failing =
            Adb { command ->
                val output = script.run(command)
                if (command is Reverse) throw failure
                output
            }
        val thrown =
            assertThrows<HarnessException> {
                runBlocking {
                    live(
                        failing,
                    ).run(APK, APK_SHA256, DIGEST, BOTH) { error("no runners before the setup") }
                }
            }
        assertEquals(failure, thrown)
        assertTrue(CLEAR in adb.lines && UNPAIR !in adb.lines, adb.lines.toString())
        assertTrue(ANIMATIONS.all { line(SettingsPut(it, "1.0")) in adb.lines }, adb.lines.toString())
    }

    @Test
    fun `what the batch changes is kept before it changes, with the baseline before the first run, then dropped`() {
        ready(runs = 1)
        var atFirstPut: Map<SettingKey, String?>? = null
        adb.effect(line(SettingsPut(ANIMATIONS.first(), "0"))) { atFirstPut = journal().left() }
        var atRun: Map<SettingKey, String?>? = null
        val end =
            runBlocking {
                live().run(APK, APK_SHA256, DIGEST, BOTH.take(1)) {
                    BatchRunners(
                        mapOf(RunMode.A to ModeRunner { _, _ -> RunOutcome(record(RunMode.A, wallMs = 5), null) }),
                        {},
                    ) { atRun = journal().left() }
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
        val kept = journal().left()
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
        journal().keep(mapOf(FONT to "1.0"))
        ready(runs = 0, A11Y to listOf(UNBOUND))
        val put = SettingsPut(FONT, "1.0")
        adb.answer(line(put), out("", exit = 1, stderr = "boom"))
        val end = run(BOTH)
        val stop =
            "the device could not be checked: the last batch on this device was not torn down, and putting back " +
                "what it changed left: putting back $FONT: ${put.line} exited 1: boom"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
        assertTrue(adb.lines.none { it.startsWith("install") }, adb.lines.toString())
        assertTrue(line(ListPackages) !in adb.lines, adb.lines.toString())
        assertEquals(mapOf(FONT to "1.0"), journal().left())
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
        assertEquals(listOf(problem), end.teardown)
        assertEquals(1, hooksClosed)
        assertTrue(journal().left() != null)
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

    @Test
    fun `a run that throws and whose reset fails keeps the baseline for the next batch, and the failure is thrown`() {
        ready(runs = 1)
        font(putBack = false)
        val failure = HarnessException("the run directory cannot be written")
        val thrown = assertThrows<HarnessException> { runOnce(FONT_TASK, { _, _ -> throw failure }) }
        assertEquals(failure, thrown)
        assertEquals("1.0", journal().left()?.get(FONT))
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
        assertEquals("1.0", journal().left()?.get(FONT))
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
        const val LIMIT = 20
        const val PORT = 47_311
        const val NONCE = "eval-1"
        const val FINGERPRINT = "google/sdk_gphone64_arm64/emu64a:16/BP22/1:userdebug/dev-keys"
        val APK: Path = Path.of("/tmp/app-debug.apk")
        val APK_SHA256 = "5e".repeat(32)
        const val INSTALLED = "/data/app/~~a1b2==/dev.phoneagent-c3d4==/base.apk"
        val DIGEST = "ab".repeat(32)
        val A11Y = line(DumpsysAccessibility)
        val STATUS = line(ToolServerStatus)
        val ENABLE = line(DebugToolServerEnable)
        val DISABLE = line(DebugToolServerDisable)
        val PAIR = line(ToolServerPair(DIGEST))
        val UNPAIR = line(ToolServerUnpair)
        val CONFIG_WRITE = line(ContentWriteStdin(ByteArray(0)))
        val CLEAR = line(ClearOwnApp)
        val HOME = line(KeyEvent(Key.HOME))
        val SDK = line(Getprop("ro.build.version.sdk"))
        const val GATEWAY = 3425
        val OK = bundle("result=ok")
        const val SERIAL = "emulator-5554"
        val FONT = SettingKey(Namespace.SYSTEM, "font_scale")
        val STAY_ON = SettingKey(Namespace.GLOBAL, "stay_on_while_plugged_in")
        val ENABLED = SettingKey(Namespace.SECURE, "enabled_accessibility_services")
        val A11Y_ON = SettingKey(Namespace.SECURE, "accessibility_enabled")
        val ANIMATIONS =
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
                .map { SettingKey(Namespace.GLOBAL, it) }
        const val BOUND = "     Bound services:{Service[label=PhoneAgent screen control]}\n     Crashed services:{}\n"
        const val UNBOUND = "     Bound services:{}\n     Crashed services:{}\n"

        fun task(id: String): Task = appsTask("browser").copy(id = id)

        /** A task whose setup sets [FONT] to 1.3. */
        val FONT_TASK = task("t").copy(setup = listOf(StepChoice(setting = SettingStep(FONT.ns, FONT.key, "1.3"))))

        val BOTH = listOf(PlannedRun(task("t"), RunMode.A, 1), PlannedRun(task("t"), RunMode.B, 1))

        fun bundle(vararg values: String) = "Result: Bundle[{${values.joinToString(", ")}}]\n"

        fun status(
            state: String,
            serving: Boolean = false,
            port: Int = PORT,
        ) = bundle("state=$state", "enabled=true", "paired=true", "port=$port", "serving=$serving")
    }
}
