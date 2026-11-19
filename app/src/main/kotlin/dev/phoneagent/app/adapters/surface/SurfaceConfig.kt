package dev.phoneagent.app.adapters.surface

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tunables of [HelperSurfaces], checked when built (a bad value fails loudly at load).
 *
 * @property maxDisplays agent displays that may exist at once, one per task (D11); more than one
 *   makes [dev.phoneagent.core.ports.SurfaceCapability.Available.concurrentTasks] true.
 * @property maxWidthPx widest agent display in pixels; a wider main display is scaled down, its
 *   density with it (design §3.5). Within the helper's display bounds.
 * @property appearWaitMs how long a created display may take to show in the display manager.
 * @property takeBackWaitMs how long a take-back waits for the app to be on top of the agent display
 *   again; shorter than the runtime's `takeBackTimeoutMs` (C8), which the wiring checks. An app
 *   that spilled onto the main display and is moved back is waited for as long ([SpillWatch]).
 * @property probeWindowWaitMs how long the probe waits, twice: for the accessibility service to show
 *   its window on the probe display (its requests, the first one included), then for accessibility
 *   to report the window there.
 * @property helperProbeMs how long the helper's calls of one probe (its own `probe()`, creating and
 *   releasing the probe display) are given within [capabilityWaitMs]; not a timeout of the calls,
 *   which as Binder calls cannot be cut off.
 * @property capabilityWaitMs how long `agentDisplay` waits for a probe under way before it gives
 *   PRIVILEGE_NOT_READY; at least the longest probe, twice [probeWindowWaitMs] plus [helperProbeMs].
 * @property pollMs time between two looks while waiting; shorter than every wait.
 * @property spillWindowMs how long after an action on an agent display starts an app that comes up
 *   on the main display counts as opened by it, and is moved back ([SpillWatch]; WP14 D18): 1 to
 *   30 s, the longest watch the helper keeps.
 * @property ownLaunchValidMs how long after this app starts another app for the user
 *   ([dev.phoneagent.app.adapters.screen.UserTaps.ownLaunch]) that app's first arrival on the main
 *   display is still the user's, by the time the arrival came up, not the time it is read: 1 ms to
 *   30 s.
 */
internal data class SurfaceConfig(
    val maxDisplays: Int = 1,
    val maxWidthPx: Int = 1_080,
    val appearWaitMs: Long = 2_000,
    val takeBackWaitMs: Long = 2_000,
    val probeWindowWaitMs: Long = 2_000,
    val helperProbeMs: Long = 2_000,
    val capabilityWaitMs: Long = 8_000,
    val pollMs: Long = 50,
    val spillWindowMs: Long = 6_000,
    val ownLaunchValidMs: Long = DEFAULT_OWN_LAUNCH_VALID_MS,
) {
    init {
        require(maxDisplays >= 1) { "maxDisplays must be at least 1, was $maxDisplays" }
        require(maxWidthPx in MIN_EDGE..MAX_EDGE) { "maxWidthPx must be in $MIN_EDGE..$MAX_EDGE, was $maxWidthPx" }
        val waits =
            mapOf(
                "appearWaitMs" to appearWaitMs,
                "takeBackWaitMs" to takeBackWaitMs,
                "probeWindowWaitMs" to probeWindowWaitMs,
            )
        val short = waits.filterValues { it <= pollMs }
        require(
            pollMs > 0 && short.isEmpty(),
        ) { "pollMs ($pollMs) must be positive and shorter than every wait: $short" }
        require(helperProbeMs > 0) { "helperProbeMs must be positive, was $helperProbeMs" }
        require(spillWindowMs in MIN_SPILL_WINDOW_MS..MAX_SPILL_WINDOW_MS) {
            "spillWindowMs must be in $MIN_SPILL_WINDOW_MS..$MAX_SPILL_WINDOW_MS, was $spillWindowMs"
        }
        require(ownLaunchValidMs in 1..MAX_SPILL_WINDOW_MS) {
            "ownLaunchValidMs must be in 1..$MAX_SPILL_WINDOW_MS, was $ownLaunchValidMs"
        }
        val longestProbe = 2 * probeWindowWaitMs + helperProbeMs
        require(capabilityWaitMs >= longestProbe) {
            "capabilityWaitMs ($capabilityWaitMs) must be at least the longest probe, twice probeWindowWaitMs " +
                "plus helperProbeMs ($longestProbe)"
        }
    }
}

/** A display's size, [width] x [height] pixels, and its density in [dpi]. */
internal data class DisplayShape(
    val width: Int,
    val height: Int,
    val dpi: Int,
) {
    internal companion object {
        /**
         * The agent display's shape for a main display of [main] in any rotation: portrait, the
         * same size in dp, scaled down with its density to at most [maxWidth] pixels wide, within
         * the helper's bounds.
         */
        fun agentFor(
            main: DisplayShape,
            maxWidth: Int,
        ): DisplayShape {
            val narrow = min(main.width, main.height)
            val scale = if (narrow > maxWidth) maxWidth.toDouble() / narrow else 1.0
            return DisplayShape(
                (narrow * scale).roundToInt().coerceIn(MIN_EDGE, MAX_EDGE),
                (max(main.width, main.height) * scale).roundToInt().coerceIn(MIN_EDGE, MAX_EDGE),
                (main.dpi * scale).roundToInt().coerceIn(MIN_DPI, MAX_DPI),
            )
        }
    }
}

/** Bounds of [SurfaceConfig.spillWindowMs]; the helper keeps a watch at most 30 s (`MainScreenLog`). */
private const val MIN_SPILL_WINDOW_MS = 1_000L
private const val MAX_SPILL_WINDOW_MS = 30_000L

/** Default of [SurfaceConfig.ownLaunchValidMs] (WP14 C r3: measured on an emulator, a cold start). */
private const val DEFAULT_OWN_LAUNCH_VALID_MS = 2_000L

/** The helper's display bounds (`DisplaySpec`): edges in pixels, density in dpi. */
private const val MIN_EDGE = 64
private const val MAX_EDGE = 4_096
private const val MIN_DPI = 60
private const val MAX_DPI = 1_200
