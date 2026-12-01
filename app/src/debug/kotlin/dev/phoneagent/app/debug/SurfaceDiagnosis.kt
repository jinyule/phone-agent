package dev.phoneagent.app.debug

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.Settings
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.surface.AndroidSurfaceDevice
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.helper.ClientHelperSource
import dev.phoneagent.app.helper.HelperClient
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource

/**
 * Debug-only diagnosis for scenario 0 (risk ★1), without the capability probe: a display the helper
 * creates with the agent display's flags, Settings started on it, then what accessibility reports
 * there (windows, the overlay window). `diag` keeps the display so a script can read
 * `dumpsys accessibility` and `dumpsys display` meanwhile; `diag-release` releases it. Also
 * `reprobe`, the probe again on a new connection of the service.
 */
internal object SurfaceDiagnosis {
    private const val WIDTH = 720
    private const val HEIGHT = 1_280
    private const val DPI = 320
    private const val WAIT_MS = 5_000L
    private const val POLL_MS = 100L
    private const val REPROBE_WAIT_MS = 15_000L
    private val frameThread by lazy { HandlerThread("wp14b-diagnosis").apply { start() } }
    private var held: Triple<HelperCore, Int, FrameSource>? = null

    /** Runs `diag` or `diag-release`. */
    suspend fun run(
        context: Context,
        step: String,
        text: String?,
        steps: SelfCheckSteps,
    ) = if (step == "diag") diagnose(context, text == "settings-first", steps) else release(steps)

    private suspend fun diagnose(
        context: Context,
        settingsFirst: Boolean,
        steps: SelfCheckSteps,
    ) {
        val helper = ClientHelperSource(HelperClient.of(context)).current() ?: return steps.stop("diag", "no helper")
        val device = AndroidSurfaceDevice(context, Handler(frameThread.looper), AgentAccessibility.host)
        val frames = device.frames(WIDTH, HEIGHT)
        val id = helper.createDisplay(frames.surface, WIDTH, HEIGHT, DPI)
        held = Triple(helper, id, frames)
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(id)
        steps.note("display $id: ${display?.let { "flags=0x${Integer.toHexString(it.flags)} name=${it.name}" }}")
        if (!settingsFirst) steps.note("probe window on the empty display $id: ${overlayWithin(id)}")
        val intent = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        steps.note("startActivity: ${helper.startActivity(id, intent, false)}")
        val start = TimeSource.Monotonic.markNow()
        val windows =
            withTimeoutOrNull(WAIT_MS) {
                var seen =
                    AgentAccessibility.host.value
                        ?.windowsOn(id)
                        .orEmpty()
                while (seen.isEmpty()) {
                    delay(POLL_MS)
                    seen =
                        AgentAccessibility.host.value
                            ?.windowsOn(id)
                            .orEmpty()
                }
                seen
            }
        val packages = windows?.map { "${it.type}:${it.root?.packageName}" }
        steps.note("windows on $id after ${start.elapsedNow().inWholeMilliseconds} ms: $packages")
        steps.note("probe window on $id with Settings up: ${overlayWithin(id)}")
        steps.check("diag", windows != null, "accessibility sees windows on display $id: ${windows != null}")
    }

    /**
     * Tries the probe window on [displayId] every [POLL_MS] for up to [WAIT_MS]: when it was first
     * shown, or the last refusal.
     */
    private suspend fun overlayWithin(displayId: Int): String {
        val start = TimeSource.Monotonic.markNow()
        var last: ProbeOverlay? = null
        withTimeoutOrNull(WAIT_MS) {
            while (last !is ProbeOverlay.Shown) {
                last = AgentAccessibility.host.value?.showProbeWindow(displayId)
                if (last !is ProbeOverlay.Shown) delay(POLL_MS)
            }
        }
        val shown = last as? ProbeOverlay.Shown
        shown?.close()
        val ms = start.elapsedNow().inWholeMilliseconds
        return if (shown != null) "shown after $ms ms" else "not shown within $ms ms: $last"
    }

    /**
     * `reprobe`: a new connection of the accessibility service is probed again (WP14 B). [text] is
     * `off` once the script turned the service off (the capability must say it is not connected),
     * or `on` once it turned it on again (a new probe must pass: after `off` nothing else makes it
     * Available). The process id tells the script whether [manager] lived on in between.
     */
    suspend fun reprobe(
        manager: HelperSurfaces?,
        text: String?,
        steps: SelfCheckSteps,
    ) {
        val surfaces = manager ?: return steps.stop("reprobe", "no manager: run probe first")
        val off = text == "off"
        steps.note("pid ${Process.myPid()}")
        val reached =
            withTimeoutOrNull(REPROBE_WAIT_MS) {
                surfaces.capability.first {
                    if (off) {
                        (it as? SurfaceCapability.Unavailable)?.reason == SurfaceUnavailableReason.PRIVILEGE_NOT_READY
                    } else {
                        it is SurfaceCapability.Available
                    }
                }
            }
        steps.note("window check: ${surfaces.lastWindowCheck}")
        steps.check("reprobe ${if (off) "off" else "on"}", reached != null, "${surfaces.capability.value}")
    }

    private fun release(steps: SelfCheckSteps) {
        val (helper, id, frames) = held ?: return steps.stop("diag-release", "nothing held")
        helper.releaseDisplay(id)
        frames.close()
        held = null
        steps.check("diag-release", true, "display $id")
    }
}
