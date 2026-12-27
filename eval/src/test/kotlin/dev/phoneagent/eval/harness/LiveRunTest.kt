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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.readText

/** A live batch from the device check to the teardown, around its runs. */
internal class LiveRunTest : LiveRunBench() {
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
        val stop =
            "the batch could not be set up: the tool server on the phone is paused: " +
                "tap \"Allow again\" on the phone, then run the batch again"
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
    fun `an installed APK whose path is not of an installed APK's shape is a device that fails its check`() {
        ready(runs = 0, line(OwnApkPath) to listOf("package:/data/app/~~a1b2==/dev.phoneagent-c3 d4==/base.apk\n"))
        val end = assertDoesNotThrow<LiveEnd> { run(BOTH) }
        val stop = "the device could not be checked: pm path printed a path that is not an installed APK's"
        assertEquals(LiveEnd(BatchEnd(emptyList(), BOTH, stop), emptyList(), null), end)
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
}
