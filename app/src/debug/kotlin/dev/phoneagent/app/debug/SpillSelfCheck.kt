package dev.phoneagent.app.debug

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import dev.phoneagent.app.adapters.screen.AndroidScreen
import dev.phoneagent.app.adapters.screen.AndroidScreenSystem
import dev.phoneagent.app.adapters.screen.FramedHost
import dev.phoneagent.app.adapters.screen.HelperInput
import dev.phoneagent.app.adapters.screen.HelperScreenSystem
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.HeldDisplay
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.adapters.surface.MuteState
import dev.phoneagent.app.adapters.surface.SpillWatch
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Direction
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * Debug checks for the agent display's port wrapped in [SpillWatch], one step per broadcast:
 *
 * ```
 * adb shell am broadcast -n dev.phoneagent/dev.phoneagent.app.debug.HelperSelfCheckReceiver \
 *     --es scenario spills --es step <open|act|observe|handoff|takeback|touches|release> [--es text …]
 * ```
 *
 * - `open`: the probe, a display for the task, Settings started on it and read back.
 * - `act`: one scroll of the agent display. `text` is `<expected>[:<hold ms>]`: `spilled` (done,
 *   effect SPILLED_BACK), `late` (not done, failed for a late spill, effect SPILLED_BACK), `kept`
 *   (done, any other effect) or `any`. The hold keeps the action open after the scroll, inside the
 *   watch, so that a script can start an app on the main display while it runs.
 * - `observe`: a snapshot (the late check runs first).
 * - `handoff`, `takeback`: the task's app to the user and back.
 * - `touches` (a measurement): for `text` ms (default 4000), how many touch-interaction
 *   starts and ends and clicks reach the service, per display, and whether touch exploration is on.
 * - `release`: the display released.
 *
 * Every step but `touches` notes the packages muted for the task, what the helper said of their
 * sound (off as confirmed, the mute dropped by the system, not known) and how many of the user's
 * taps are kept (a count only: taps are never logged). The steps use the app's agent displays
 * ([AppSurfaces]); `open` stops as `busy` while a task the user started holds one. The port lives in
 * this process between broadcasts. Each step's last line is `PASS` or `FAIL: …`.
 */
internal object SpillSelfCheck {
    private const val WAIT_MS = 15_000L
    private const val POLL_MS = 100L
    private const val TOUCHES_MS = 4_000L
    private const val LATE = "an app opened on the user's screen after the last action"
    private val task = TaskId("spill-self-check")
    private var port: ScreenPort? = null
    private var holding: HoldingPort? = null
    private var ticket: HandoffTicket? = null
    private var down = true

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
        if (step == "open" && steps.freeSurfaces(context, setOf(task)) == null) return
        val surfaces = AppSurfaces.of(context)
        when (step) {
            "open" -> open(context, surfaces, steps)
            "act" -> act(surfaces, text, steps)
            "observe" -> observe(surfaces, steps)
            "handoff" -> handOff(surfaces, steps)
            "takeback" -> takeBack(surfaces, steps)
            "touches" -> touches(context, text, steps)
            "release" -> release(context, surfaces, steps)
            else -> steps.stop("step", "unknown step '$step'")
        }
    }

    /** The probe, a display for the task, the watched port over it; Settings started and read back. */
    private suspend fun open(
        context: Context,
        manager: HelperSurfaces,
        steps: SelfCheckSteps,
    ) {
        val capability = withTimeoutOrNull(WAIT_MS) { manager.capability.first { it != SurfaceCapability.Unknown } }
        val allocation =
            if (steps.check("capability", capability is SurfaceCapability.Available, "$capability")) {
                manager.agentDisplay(task)
            } else {
                null
            }
        val held = manager.displayOf(task)
        if (!steps.check("agentDisplay", allocation is SurfaceAllocation.Ready && held != null, "$allocation")) return
        checkNotNull(held)
        val system = AndroidScreenSystem(context)
        val screen =
            AndroidScreen(
                surface = held.ref,
                connection = { AgentAccessibility.host.value?.let { FramedHost(it, held.displayId, held.frames) } },
                system = HelperScreenSystem(system, held.helper) { manager.started(task, it) },
                analyzer = selfCheckAnalyzer(context),
                options = AndroidScreen.Options(injector = HelperInput(held.helper)),
            )
        val hold = HoldingPort(screen)
        holding = hold
        val watched = SpillWatch(hold, held, { AgentAccessibility.host.value }, system)
        port = watched
        steps.note("agent display ${held.displayId}")
        val launched = watched.launch(LaunchTarget.App(SETTINGS, cold = true))
        steps.check("launch settings", launched.status == ActionOutcome.Status.Ok, describeOutcome(launched))
        val snapshot = watched.snapshot()
        steps.check("snapshot pkg", snapshot.pkg == SETTINGS, describeScreen(snapshot))
        noteState(held, steps)
    }

    /** One scroll, judged against what `text` expects (see the class). */
    private suspend fun act(
        surfaces: HelperSurfaces,
        text: String?,
        steps: SelfCheckSteps,
    ) {
        val watched = port ?: return steps.stop("act", "no port: run open first")
        val expected = text?.substringBefore(':') ?: "any"
        val holdMs = text?.substringAfter(':', "")?.toLongOrNull() ?: 0L
        holding?.holdMs = holdMs
        val direction = if (down) Direction.DOWN else Direction.UP
        down = !down
        val start = TimeSource.Monotonic.markNow()
        val outcome =
            try {
                watched.act(UiAction.Scroll(null, direction), null, judged = null, check = ActionCheck.UNCHECKED)
            } finally {
                holding?.holdMs = 0
            }
        val done = outcome.status == ActionOutcome.Status.Ok
        val spilled = outcome.effect == ActionOutcome.Effect.SPILLED_BACK
        val late = (outcome.status as? ActionOutcome.Status.Failed)?.reason?.startsWith(LATE) == true
        val passed =
            when (expected) {
                "spilled" -> done && spilled
                "late" -> late && spilled
                "kept" -> done && !spilled
                else -> true
            }
        val ms = start.elapsedNow().inWholeMilliseconds
        steps.check("act $expected (held $holdMs ms, $ms ms in all)", passed, describeOutcome(outcome))
        surfaces.displayOf(task)?.let { noteState(it, steps) }
    }

    /** A snapshot, the late check before it. */
    private suspend fun observe(
        surfaces: HelperSurfaces,
        steps: SelfCheckSteps,
    ) {
        val watched = port ?: return steps.stop("observe", "no port: run open first")
        val snapshot = watched.snapshot()
        steps.check("observe", true, describeScreen(snapshot))
        surfaces.displayOf(task)?.let { noteState(it, steps) }
    }

    private suspend fun handOff(
        manager: HelperSurfaces,
        steps: SelfCheckSteps,
    ) {
        val handed = manager.handToUser(task, HandoffKind.OTHER)
        ticket = handed
        steps.check("handToUser", true, "$handed")
    }

    private suspend fun takeBack(
        manager: HelperSurfaces,
        steps: SelfCheckSteps,
    ) {
        val handed = ticket
        if (handed == null) return steps.stop("takeback", "no handoff: run open and handoff first")
        val back = manager.takeBack(handed)
        ticket = null
        steps.check("takeBack", back == handed.from, "$back")
        manager.displayOf(task)?.let { noteState(it, steps) }
    }

    /**
     * Measures the touch events that reach the service, per type and display, while the script
     * taps the main display.
     */
    private suspend fun touches(
        context: Context,
        text: String?,
        steps: SelfCheckSteps,
    ) {
        val host = AgentAccessibility.host.value ?: return steps.stop("touches", "the service is not connected")
        val ms = text?.toLongOrNull() ?: TOUCHES_MS
        val counts = ConcurrentHashMap<String, Int>()
        coroutineScope {
            val counting =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    host.events.collect { event ->
                        touchName(event.type)?.let { counts.merge("$it on ${event.displayId}", 1, Int::plus) }
                    }
                }
            delay(ms)
            counting.cancel()
        }
        val exploring = context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled
        steps.note("touches in $ms ms: ${counts.toSortedMap()}; touch exploration ${if (exploring) "on" else "off"}")
        steps.check("touches measured", true)
    }

    private suspend fun release(
        context: Context,
        manager: HelperSurfaces,
        steps: SelfCheckSteps,
    ) {
        val id = manager.displayOf(task)?.displayId ?: return steps.stop("release", "no display")
        manager.release(task)
        port = null
        holding = null
        ticket = null
        val displays = context.getSystemService(DisplayManager::class.java)
        val gone = withTimeoutOrNull(WAIT_MS) { while (displays.getDisplay(id) != null) delay(POLL_MS) } != null
        steps.check("display gone", gone, "display $id")
    }

    /**
     * The packages muted for the task, what the helper said of each one's sound, the agent
     * display's top task, how many of the user's taps are kept.
     */
    private fun noteState(
        held: HeldDisplay,
        steps: SelfCheckSteps,
    ) {
        val top =
            try {
                "${held.helper.topTask(held.displayId)}"
            } catch (unanswered: HelperCallException) {
                // A note only; the step's checks say whether the helper is there.
                "not answered ($unanswered)"
            }
        val taps =
            AgentAccessibility.host.value
                ?.userTaps
                ?.recent()
                ?.size
        val sound = held.sound.entries.groupBy({ it.value }, { it.key })
        steps.note(
            "muted for the task: ${held.mutes()}; sound off (confirmed): ${sound[MuteState.MUTED].orEmpty()}; " +
                "mute dropped by the system: ${sound[MuteState.DROPPED].orEmpty()}; " +
                "sound not known: ${sound[MuteState.UNKNOWN].orEmpty()}; " +
                "agent display top task $top; user taps kept: $taps",
        )
    }
}

/**
 * [port], each action of which stays open [holdMs] after it returned: inside a [SpillWatch], the
 * time a script has to start an app on the main display while the action runs.
 */
private class HoldingPort(
    private val port: ScreenPort,
) : ScreenPort by port {
    @Volatile
    var holdMs = 0L

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome = port.act(action, on, judged, check).also { delay(holdMs) }
}

/** The name of a touch or click event type, `null` for other types. */
private fun touchName(type: Int): String? =
    when (type) {
        AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> "TOUCH_INTERACTION_START"
        AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> "TOUCH_INTERACTION_END"
        AccessibilityEvent.TYPE_VIEW_CLICKED -> "VIEW_CLICKED"
        AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> "VIEW_LONG_CLICKED"
        else -> null
    }
