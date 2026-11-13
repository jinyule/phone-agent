package dev.phoneagent.app.adapters.surface

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import dev.phoneagent.app.adapters.screen.FrameSource
import dev.phoneagent.app.adapters.screen.ImageReaderFrames
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.core.ExcludeFromCoverage
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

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

    /** The connected accessibility service, or `null` when it is not. */
    fun accessibility(): ScreenHost?
}

/**
 * [SurfaceDevice] of this app: the display manager of [context], frames read on [frameThread], and
 * the accessibility service [accessibility] gives.
 */
@ExcludeFromCoverage(reason = "thin calls into the display manager and ImageReader; checked on the device (WP14 B)")
internal class AndroidSurfaceDevice(
    context: Context,
    private val frameThread: Handler,
    private val accessibility: () -> ScreenHost?,
) : SurfaceDevice {
    private val displays = context.applicationContext.getSystemService(DisplayManager::class.java)

    override val sdk: Int = Build.VERSION.SDK_INT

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

    override fun accessibility(): ScreenHost? = accessibility.invoke()
}

/**
 * The capability probe (design §5.1): the helper's own `probe()` must pass, then the accessibility
 * service must see a window of its own on a small display the helper created (decisions.md: a ROM
 * may hide other displays from accessibility). Any failure is [SurfaceUnavailableReason.PROBE_FAILED]
 * with what failed, in English.
 */
internal class SurfaceProber(
    private val device: SurfaceDevice,
    private val config: SurfaceConfig,
) {
    /** The capability [helper] gives; never throws but for cancellation. */
    suspend fun probe(helper: HelperCore): SurfaceCapability {
        val problem = helperProblem(helper) ?: windowProblem(helper)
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

    private suspend fun windowProblem(helper: HelperCore): String? {
        val frames = device.frames(PROBE.width, PROBE.height)
        val id = created(helper, frames.surface)
        return if (id < 0) {
            frames.close()
            "accessibility: the helper did not create the probe display ($id)"
        } else {
            try {
                seenOn(id)
            } finally {
                released(helper, id)
                frames.close()
            }
        }
    }

    private suspend fun seenOn(displayId: Int): String? {
        val host = device.accessibility()
        val window = host?.showProbeWindow(displayId)
        return when {
            host == null -> "accessibility: the service is not connected"
            window == null -> "accessibility: the service could not put a window on the probe display"
            else -> window.use { awaitWindow(host, displayId) }
        }
    }

    private suspend fun awaitWindow(
        host: ScreenHost,
        displayId: Int,
    ): String? {
        val seen =
            withTimeoutOrNull(config.probeWindowWaitMs) {
                while (host.windowsOn(displayId).isEmpty()) delay(config.pollMs)
            }
        return if (seen != null) {
            null
        } else {
            "accessibility: no window shows on a display the helper created within ${config.probeWindowWaitMs} ms " +
                "(this system may hide other displays from accessibility)"
        }
    }

    private companion object {
        const val TAG = "PhoneAgentSurfaceProbe"

        /** The probe display: small, at mdpi. */
        val PROBE = DisplayShape(360, 720, 160)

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
