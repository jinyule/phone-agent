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
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.io.path.readText

/** A fake device, gateway and server a live batch runs on, from the device check to the teardown. */
internal open class LiveRunBench {
    @TempDir
    lateinit var runs: Path

    protected var adb = FakeAdb()
    protected val web = FakeWebServer.start(0) { 1L }
    protected var budget = RequestBudget(LIMIT)
    protected val ran = mutableListOf<String>()
    protected var runnersPort: Int? = null
    protected lateinit var writer: RunWriter
    protected var runId = 0

    @AfterEach
    fun close() = web.close()

    protected var withGateway = true

    /** How long the teardown, and the hook, wait for the command in flight. */
    protected var teardownDeadline: Duration = Duration.ofSeconds(30)

    protected lateinit var gate: GatedAdb

    protected fun live(
        transport: Adb = adb,
        unlogged: () -> String? = { null },
    ): LiveRun {
        gate = GatedAdb(transport)
        writer = RunWriter.create(runs, "20261122T010203Z-a1b2c${runId++}", Redaction(listOf(Secret("never-written"))))
        val config = LiveConfig.of(mapOf("PA_EVAL_API_KEY" to "k"), mapOf("eval.maxRequests" to "$LIMIT"))
        val phone =
            LivePhone(
                gate,
                BatchDevice(gate, TEST_DEVICE) {},
                ToolServer(gate) {},
                PhoneModelConfig(gate) {},
                unlogged,
            ) { task -> TaskDevice(gate, task, TEST_DEVICE, { Path.of("/nowhere", it) }) }
        val gateway = if (withGateway) BatchGateway(config, budget) else null
        return LiveRun(phone, gateway, writer, web, BatchGuards(journal(), hooks, teardownDeadline)) { NONCE }
    }

    protected fun journal() = BatchJournal(runs, SERIAL)

    protected val hooksAdded = mutableListOf<() -> Unit>()
    protected var hooksClosed = 0
    protected val hooks =
        ShutdownHooks { hook ->
            hooksAdded += hook
            AutoCloseable { hooksClosed++ }
        }

    protected val builds = mutableListOf<String>()
    protected var build = BuildCheck { builds += "checked at ${adb.lines.size}" }

    /** What a batch that read the baseline leaves, torn down no further: [values] over each tracked setting unset. */
    protected fun leftBehind(vararg values: Pair<SettingKey, String?>): Map<SettingKey, String?> =
        TRACKED_SETTINGS.associateWith { "" } +
            ANIMATIONS.associateWith { "1.0" } +
            listOf(STAY_ON, ENABLED, A11Y_ON).associateWith { "" } +
            values

    protected fun run(plan: List<PlannedRun>): LiveEnd =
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
    protected fun ready(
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

    protected companion object {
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
