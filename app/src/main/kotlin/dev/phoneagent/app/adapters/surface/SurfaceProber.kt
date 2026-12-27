package dev.phoneagent.app.adapters.surface

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.ImageReaderFrames
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ExcludeFromCoverage
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** What [HelperSurfaces] needs from the device besides the helper; a fake in tests. */
internal interface SurfaceDevice {
    /** The device's API level. */
    val sdk: Int

    /** The main display's shape in its current rotation. */
    fun mainDisplay(): DisplayShape

    /** Whether the display manager knows [displayId]. */
    fun displayExists(displayId: Int): Boolean

    /** A new source of [width] x [height] frames, its surface ready for `createDisplay`. */
    fun frames(
        width: Int,
        height: Int,
    ): FrameSource

    /** The connected accessibility service, `null` while it is not; each new connection is a new value. */
    val accessibility: StateFlow<ScreenHost?>

    /** The monotonic clock the probe's wait is measured with. */
    val time: TimeSource

    /** The clock accessibility events are timed with (`SystemClock.uptimeMillis`). */
    fun uptimeMs(): Long
}

/**
 * [SurfaceDevice] of this app: the display manager of [context], frames read on [frameThread], and
 * the accessibility service [accessibility] gives.
 */
@ExcludeFromCoverage(reason = "thin calls into the display manager and ImageReader; checked on the device (WP14 B)")
internal class AndroidSurfaceDevice(
    context: Context,
    private val frameThread: Handler,
    override val accessibility: StateFlow<ScreenHost?>,
) : SurfaceDevice {
    private val displays = context.applicationContext.getSystemService(DisplayManager::class.java)

    override val sdk: Int = Build.VERSION.SDK_INT

    override val time: TimeSource = TimeSource.Monotonic

    override fun uptimeMs(): Long = SystemClock.uptimeMillis()

    override fun mainDisplay(): DisplayShape {
        val metrics = DisplayMetrics()
        // The real size in pixels; the replacement (WindowMetrics) needs a window context.
        @Suppress("DEPRECATION")
        displays.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        return DisplayShape(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
    }

    override fun displayExists(displayId: Int): Boolean = displays.getDisplay(displayId) != null

    override fun frames(
        width: Int,
        height: Int,
    ): FrameSource = FrameSource(ImageReaderFrames(width, height, frameThread))
}

/**
 * The capability probe (design §5.1): the helper's own `probe()` must pass, then the accessibility
 * service must see a window on a probe display (a ROM may hide displays it
 * did not create from accessibility). The probe display is made like an agent display, by the
 * helper's `createDisplay` with the same flags into an ImageReader of this app, only smaller; the
 * service shows its own 1x1 window there ([ScreenHost.showProbeWindow]: transparent, no focus,
 * touchable so that accessibility reports it, never on the main display), the probe waits for an
 * accessibility overlay to show among the service's windows of that display (another app's window
 * there, a Presentation, is not counted), then removes the window and releases the
 * display whatever happened.
 * Any failure is [SurfaceUnavailableReason.PROBE_FAILED] with what failed, in English; what the
 * window check saw (how many windows, after how long) is [lastWindowCheck].
 *
 * The cost, once per helper and per connection of the service ([HelperSurfaces] probes again
 * when either changes): one more display created and released, and up to twice
 * [SurfaceConfig.probeWindowWaitMs] of waiting (for the window to be taken, then to show).
 */
internal class SurfaceProber(
    private val device: SurfaceDevice,
    private val config: SurfaceConfig,
) {
    /** What the last window check saw, or why it failed; `null` before the first one ran. */
    @Volatile
    var lastWindowCheck: String? = null
        private set

    /**
     * The capability [helper] and the service's connection [host] give; a helper call not answered
     * is PROBE_FAILED, and anything system or vendor code throws is passed on.
     */
    suspend fun probe(
        helper: HelperCore,
        host: ScreenHost,
    ): SurfaceCapability {
        val problem = helperProblem(helper) ?: windowProblem(helper, host)
        return if (problem == null) {
            SurfaceCapability.Available(concurrentTasks = config.maxDisplays > 1)
        } else {
            SurfaceCapability.Unavailable(SurfaceUnavailableReason.PROBE_FAILED, problem)
        }
    }

    private fun helperProblem(helper: HelperCore): String? {
        val report =
            try {
                helper.probe()
            } catch (unanswered: HelperCallException) {
                // A helper without capabilities (NOT_IMPLEMENTED) or one that died fails the probe.
                return unanswered.message
            }
        return if (report.ok) null else report.failures.joinToString("; ").ifEmpty { "the helper's probe did not pass" }
    }

    private suspend fun windowProblem(
        helper: HelperCore,
        host: ScreenHost,
    ): String? {
        val frames = device.frames(PROBE.width, PROBE.height)
        val check =
            try {
                checkOn(helper, host, created(helper, frames.surface))
            } finally {
                frames.close()
            }
        lastWindowCheck = check.note
        return check.problem
    }

    private suspend fun checkOn(
        helper: HelperCore,
        host: ScreenHost,
        displayId: Int,
    ): WindowCheck =
        when {
            displayId == Display.DEFAULT_DISPLAY -> {
                failed("accessibility: the helper gave the main display ($displayId) as the probe display")
            }

            displayId < 0 -> {
                failed("accessibility: the helper did not create the probe display ($displayId)")
            }

            else -> {
                try {
                    seenOn(host, displayId)
                } finally {
                    released(helper, displayId)
                }
            }
        }

    private suspend fun seenOn(
        host: ScreenHost,
        displayId: Int,
    ): WindowCheck {
        val start = device.time.markNow()
        return when (val window = shown(host, displayId)) {
            is ProbeOverlay.Refused -> {
                failed(
                    "accessibility: the service could not put a window on the probe display within " +
                        "${config.probeWindowWaitMs} ms: ${window.reason}",
                )
            }

            is ProbeOverlay.Shown -> {
                window.use { awaitWindow(host, displayId, start) }
            }
        }
    }

    /**
     * The probe window on [displayId], tried again every [SurfaceConfig.pollMs] while refused, for
     * up to [SurfaceConfig.probeWindowWaitMs], the first request included: accessibility adds the
     * service's overlay token for a new display a little after the display exists, and until then
     * the window is refused ("token null"). The last refusal when the wait ends, or
     * one saying the request timed out when the first one was not answered within it (a service
     * whose main thread is stuck). A window shown is the caller's to close once this returns it;
     * until then, a cancellation included, this closes it.
     */
    private suspend fun shown(
        host: ScreenHost,
        displayId: Int,
    ): ProbeOverlay {
        var last: ProbeOverlay = ProbeOverlay.Refused("the probe window request timed out")
        var handedOver = false
        try {
            withTimeoutOrNull(config.probeWindowWaitMs) {
                last = host.showProbeWindow(displayId)
                while (last is ProbeOverlay.Refused) {
                    delay(config.pollMs)
                    last = host.showProbeWindow(displayId)
                }
            }
            handedOver = true
            return last
        } finally {
            if (!handedOver) (last as? ProbeOverlay.Shown)?.close()
        }
    }

    private suspend fun awaitWindow(
        host: ScreenHost,
        displayId: Int,
        start: TimeMark,
    ): WindowCheck {
        val windows =
            withTimeoutOrNull(config.probeWindowWaitMs) {
                var seen = overlaysOn(host, displayId)
                while (seen == 0) {
                    delay(config.pollMs)
                    seen = overlaysOn(host, displayId)
                }
                seen
            }
        return if (windows == null) {
            failed(
                "accessibility: no window shows on a display the helper created within " +
                    "${config.probeWindowWaitMs} ms (this system may hide other displays from accessibility)",
            )
        } else {
            val ms = start.elapsedNow().inWholeMilliseconds
            WindowCheck(null, "probe display $displayId: $windows window(s) seen by accessibility after $ms ms")
        }
    }

    /** How many accessibility overlays, the kind of window the probe shows, are on [displayId]. */
    private fun overlaysOn(
        host: ScreenHost,
        displayId: Int,
    ): Int = host.windowsOn(displayId).count { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }

    /** The window check's [problem], `null` when it passed, and what it saw ([note]). */
    private class WindowCheck(
        val problem: String?,
        val note: String,
    )

    private companion object {
        const val TAG = "PhoneAgentSurfaceProbe"

        /** The probe display: small, at mdpi. */
        val PROBE = DisplayShape(360, 720, 160)

        fun failed(problem: String) = WindowCheck(problem, problem)

        fun created(
            helper: HelperCore,
            surface: Surface,
        ): Int =
            try {
                helper.createDisplay(surface, PROBE.width, PROBE.height, PROBE.dpi)
            } catch (unanswered: HelperCallException) {
                // Reported like a refusal: the probe display is not there either way.
                Log.w(TAG, "the probe display was not created", unanswered)
                UNANSWERED
            }

        /** What [created] answers when the helper did not: below every `DisplayResult`. */
        const val UNANSWERED = -100
    }
}
