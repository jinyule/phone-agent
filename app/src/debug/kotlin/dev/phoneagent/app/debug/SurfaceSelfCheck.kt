package dev.phoneagent.app.debug

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.AndroidScreenSystem
import dev.phoneagent.app.adapters.screen.FramedHost
import dev.phoneagent.app.adapters.screen.HelperInput
import dev.phoneagent.app.adapters.screen.HelperScreenSystem
import dev.phoneagent.app.adapters.surface.AndroidSurfaceDevice
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.SurfaceConfig
import dev.phoneagent.app.helper.ClientHelperSource
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Debug-only WP14 B device scenarios (design §8 B, 1–8) on an agent display, one step per broadcast:
 *
 * ```
 * adb shell am broadcast -n dev.phoneagent/dev.phoneagent.app.debug.HelperSelfCheckReceiver \
 *     --es scenario surfaces --es step <probe|open|input|frame|type|handoff|takeback|release|p3|cleanup> [--es text …]
 * ```
 *
 * `text` is, for `input`, how the name of the row to open starts (default `Network`) and, for
 * `type`, what to type (default `wifi`): a system in another language names its rows differently.
 * Besides: `reprobe` with `text` `off` or `on`, and `diag`/`diag-release` ([SurfaceDiagnosis]).
 *
 * The manager and the task's screen port live in this process between broadcasts, so a script can
 * check the main display (`dumpsys`) between two steps. Each step's last line is `PASS` or `FAIL: …`.
 */
internal object SurfaceSelfCheck {
    private const val WAIT_MS = 15_000L
    private const val POLL_MS = 100L
    private const val SETTLE_MS = 2_000L
    private const val ONE_AT_A_TIME = "another app is with the user; one handoff at a time"
    private val task = TaskId("wp14b-device")
    private val second = TaskId("wp14b-device-second")
    private val frameThread by lazy { HandlerThread("wp14b-frames").apply { start() } }
    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())
    private var surfaces: HelperSurfaces? = null
    private var screen: AndroidScreen? = null
    private var ticket: HandoffTicket? = null

    fun run(
        context: Context,
        step: String,
        text: String?,
    ): List<String> {
        val steps = SelfCheckSteps()
        try {
            runBlocking { step(context, step, text, steps) }
        } catch (unavailable: IOException) {
            // The port and the manager report an agent display that is gone or not ready this way.
            steps.fail(step, "$unavailable")
        }
        return steps.lines()
    }

    private suspend fun step(
        context: Context,
        step: String,
        text: String?,
        steps: SelfCheckSteps,
    ) {
        when (step) {
            "probe" -> probe(context, steps)
            "diag", "diag-release" -> SurfaceDiagnosis.run(context, step, text, steps)
            "reprobe" -> SurfaceDiagnosis.reprobe(surfaces, text, steps)
            "open" -> open(context, steps)
            "input", "frame", "type" -> screenStep(step, text, steps)
            "handoff" -> handOff(steps)
            "takeback" -> takeBack(steps)
            "release" -> release(context, steps)
            "p3" -> p3(context, steps)
            "cleanup" -> cleanup(steps)
            else -> steps.stop("step", "unknown step '$step'")
        }
    }

    private suspend fun screenStep(
        step: String,
        text: String?,
        steps: SelfCheckSteps,
    ) = when (step) {
        "input" -> SurfaceScreenChecks.input(screen, steps, text ?: "Network")
        "frame" -> SurfaceScreenChecks.frame(screen, surfaces?.displayOf(task)?.displayId, steps)
        else -> SurfaceScreenChecks.type(screen, steps, text ?: "wifi")
    }

    private fun surfaces(context: Context): HelperSurfaces =
        surfaces ?: HelperSurfaces(
            ClientHelperSource(HelperClient.of(context)),
            AndroidSurfaceDevice(context, Handler(frameThread.looper), AgentAccessibility.host),
            scope,
            SurfaceConfig(maxDisplays = 2),
        ).also { surfaces = it }

    /**
     * Scenario 0, risk ★1: the capability probe, with what its window check saw (how many windows
     * accessibility reported on the helper's probe display, after how long). Probes once per helper:
     * a later run reports the same probe until the helper is restarted.
     */
    private suspend fun probe(
        context: Context,
        steps: SelfCheckSteps,
    ) {
        val manager = surfaces(context)
        val capability = withTimeoutOrNull(WAIT_MS) { manager.capability.first { it != SurfaceCapability.Unknown } }
        steps.note("window check: ${manager.lastWindowCheck}")
        steps.check("probe", capability is SurfaceCapability.Available, "$capability")
    }

    /** Scenario 1: probe, a display for the task, Settings started on it and read back. */
    private suspend fun open(
        context: Context,
        steps: SelfCheckSteps,
    ) {
        val manager = surfaces(context)
        val capability = withTimeoutOrNull(WAIT_MS) { manager.capability.first { it != SurfaceCapability.Unknown } }
        val allocation =
            if (steps.check("capability", capability is SurfaceCapability.Available, "$capability")) {
                manager.agentDisplay(task)
            } else {
                null
            }
        steps.note("window check: ${manager.lastWindowCheck}")
        val held = manager.displayOf(task)
        if (!steps.check("agentDisplay", allocation is SurfaceAllocation.Ready && held != null, "$allocation")) return
        checkNotNull(held)
        val port =
            AndroidScreen(
                surface = held.ref,
                connection = { AgentAccessibility.host.value?.let { FramedHost(it, held.displayId, held.frames) } },
                system = HelperScreenSystem(AndroidScreenSystem(context), held.helper) { manager.started(task, it) },
                analyzer = selfCheckAnalyzer(context),
                options = AndroidScreen.Options(injector = HelperInput(held.helper)),
            )
        screen = port
        val launched = port.launch(LaunchTarget.App(SETTINGS, cold = true))
        steps.check("launch settings", launched.status == ActionOutcome.Status.Ok, describeOutcome(launched))
        val snapshot = port.snapshot()
        steps.check("snapshot pkg", snapshot.pkg == SETTINGS, describeScreen(snapshot))
    }

    /** Scenario 5, first half: the task's app goes to the main display; a second task's handoff then fails. */
    private suspend fun handOff(steps: SelfCheckSteps) {
        val manager = surfaces ?: return steps.stop("handoff", "no manager: run open first")
        val handed = manager.handToUser(task, HandoffKind.OTHER)
        ticket = handed
        steps.check("handToUser", true, "$handed")
        val other = manager.agentDisplay(second)
        val refused =
            try {
                manager.handToUser(second, HandoffKind.OTHER)
                "not refused"
            } catch (expected: ScreenUnavailableException) {
                // D12: a second handoff while one is open fails before anything moves.
                expected.message
            }
        steps.check("second handoff refused", refused == ONE_AT_A_TIME, "$other: $refused")
        manager.release(second)
    }

    /** Scenario 5, second half: the app comes back on top of the agent display and is read again. */
    private suspend fun takeBack(steps: SelfCheckSteps) {
        val manager = surfaces
        val handed = ticket
        if (manager == null || handed == null) {
            steps.fail("takeback", "no handoff: run open and handoff first")
        } else {
            val back = manager.takeBack(handed)
            ticket = null
            steps.check("takeBack", back == handed.from, "$back")
            val snapshot = screen?.snapshot()
            steps.check("read again", snapshot?.pkg == SETTINGS, snapshot?.let(::describeScreen) ?: "no screen")
        }
    }

    /** Scenario 7: release; the display goes away (the script checks the mutes with `appops get`). */
    private suspend fun release(
        context: Context,
        steps: SelfCheckSteps,
    ) {
        val id = surfaces?.displayOf(task)?.displayId ?: return steps.stop("release", "no display")
        surfaces?.release(task)
        screen = null
        val displays = context.getSystemService(DisplayManager::class.java)
        val gone = withTimeoutOrNull(WAIT_MS) { while (displays.getDisplay(id) != null) delay(POLL_MS) } != null
        steps.check("display gone", gone, "display $id")
    }

    /** Scenario 8, a measurement only: this app starts Settings on a display the helper made. */
    private suspend fun p3(
        context: Context,
        steps: SelfCheckSteps,
    ) {
        val manager = surfaces(context)
        val allocation = manager.agentDisplay(task)
        val id = (allocation as? SurfaceAllocation.Ready)?.surface?.displayId ?: return steps.stop("p3", "$allocation")
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle()
        val intent = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val outcome =
            try {
                context.startActivity(intent, options)
                "started"
            } catch (refused: SecurityException) {
                // The measurement: whether the system lets this app start on the helper's display.
                "SecurityException: ${refused.message}"
            }
        delay(SETTLE_MS)
        val packages =
            AgentAccessibility.host.value
                ?.windowsOn(id)
                ?.mapNotNull { it.root?.packageName }
        steps.note("p3: $outcome; packages on display $id: $packages")
        steps.check("p3 measured", true)
        manager.release(task)
    }

    /** Scenario 9's app side: every display released. */
    private suspend fun cleanup(steps: SelfCheckSteps) {
        surfaces?.release(task)
        surfaces?.release(second)
        screen = null
        ticket = null
        steps.check("cleanup", true)
    }
}
