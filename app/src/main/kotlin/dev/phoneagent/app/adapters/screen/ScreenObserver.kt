package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.min
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Builds [ScreenSnapshot]s of one surface and remembers them in [history]; [secure] holds the
 * windows found to show FLAG_SECURE content, whose snapshots say so for as long as a capture of
 * the window says so (each read captures a marked top window again).
 *
 * On the agent display a read that finds no window is not the screen yet: it is made
 * again every [ScreenTimings.noWindowPollMs] until a window shows, for [ScreenTimings.noWindowWaitMs]
 * in all, the reads' own time on [ScreenSystem.uptimeMs] included; still none then, the snapshot
 * carries [ScreenFlag.NO_WINDOW]. The main display is read once.
 */
internal class ScreenObserver(
    private val surface: SurfaceRef,
    private val system: ScreenSystem,
    private val analyzer: SnapshotAnalyzer,
    private val snapshotIds: () -> SnapshotId,
    val history: SnapshotHistory,
    private val timings: ScreenTimings = ScreenTimings(),
) {
    /** The windows found to show secure content, each captured within [ScreenTimings.screenshotWaitMs]. */
    val secure: SecureWindows = SecureWindows(timings.screenshotWaitMs)
    private val agentDisplay = surface.kind == SurfaceKind.AGENT

    // Highest ref number handed out by this port (RefCarrier never reuses one).
    private var lastRef = 0

    /**
     * Reads the display at [detail] (again while the agent display shows no window, see the class
     * comment) and registers the result as a new snapshot, which says it was read at [detail] and
     * how the display takes touches ([DisplayGeometry.touch]); refs carry over from the latest one.
     */
    suspend fun observe(
        host: ScreenHost,
        geometry: DisplayGeometry,
        detail: SnapshotDetail,
    ): ScreenSnapshot = readBack(host, geometry, detail).snapshot

    /**
     * [observe], also giving the package of the top-most application window in the same read
     * ([TreeRead.topApplication]), and whether that window's package cannot be read: what a launch
     * is confirmed by, where the snapshot's package may come from a window under it.
     */
    suspend fun readBack(
        host: ScreenHost,
        geometry: DisplayGeometry,
        detail: SnapshotDetail,
    ): ReadBack {
        val start = system.uptimeMs()
        var windows = host.windowsOn(surface.displayId)
        var read = ScreenReader.read(windows, geometry, system.ownPackage)
        var paused = 0L
        var waited = system.uptimeMs() - start
        while (agentDisplay && read.noWindow && waited < timings.noWindowWaitMs) {
            val pause = min(timings.noWindowPollMs, timings.noWindowWaitMs - waited)
            delay(pause)
            paused += pause
            windows = host.windowsOn(surface.displayId)
            read = ScreenReader.read(windows, geometry, system.ownPackage)
            // The pauses alone count where the clock does not move with them (virtual time).
            waited = max(paused, system.uptimeMs() - start)
        }
        // A consumer may skip frames of SECURE screens, so the mark is checked here, not only by frame().
        if (read.topWindow?.let { it in secure } == true) secure.probe(host, windows)
        val carried = RefCarrier.carry(history.newest()?.tree, read.nodes, lastRef)
        lastRef = carried.lastUsed
        val elements = read.project(carried.refs, detail)
        val activity = activityOf(host, read.pkg)
        val flags = flagsOf(read)
        val snapshot =
            ScreenSnapshot(
                id = snapshotIds(),
                surface = surface,
                pkg = read.pkg,
                activity = activity,
                elements = elements,
                ocr = null,
                quality = analyzer.quality(elements, surface, flags),
                flags = flags,
                fingerprint = analyzer.fingerprint(read.pkg, activity, elements, ocr = null),
                detail = detail,
                touch = geometry.touch,
            )
        history.put(Observed(snapshot, detail, carried.tree, read.touchWindows, read.topWindow))
        return ReadBack(snapshot, read.topApplication, read.topUnreadable)
    }

    /**
     * Reads the display before an action, keeping what the effect is judged against: the screen
     * as [detail] shows it, which is also the detail of the read after the action; [started] is
     * when the action began. Not registered.
     */
    fun baseline(
        host: ScreenHost,
        geometry: DisplayGeometry,
        detail: SnapshotDetail,
        started: TimeMark = TimeSource.Monotonic.markNow(),
    ): Baseline {
        val read = ScreenReader.read(host.windowsOn(surface.displayId), geometry, system.ownPackage)
        val elements = read.provisional(detail)
        val fingerprint = analyzer.fingerprint(read.pkg, activityOf(host, read.pkg), elements, ocr = null)
        return Baseline(read, detail, fingerprint, started)
    }

    private fun flagsOf(read: TreeRead): Set<ScreenFlag> =
        buildSet {
            if (read.topWindow?.let { it in secure } == true) add(ScreenFlag.SECURE)
            if (read.keyboard) add(ScreenFlag.KEYBOARD)
            if (read.pkg != null && read.pkg in system.pickerPackages()) add(ScreenFlag.SYSTEM_PICKER)
            if (system.locked()) add(ScreenFlag.LOCKED)
            // Called by observe after its reads again: no window here is no window to the end of the wait.
            if (agentDisplay && read.noWindow) add(ScreenFlag.NO_WINDOW)
        }

    /** The activity behind [pkg]'s latest window-state change on this display, when it is an activity. */
    private fun activityOf(
        host: ScreenHost,
        pkg: String?,
    ): String? =
        pkg?.let {
            host
                .recentWindowStates(surface.displayId)
                .firstOrNull { event ->
                    event.packageName == pkg && event.className != null &&
                        system.isActivity(pkg, event.className)
                }?.className
        }
}

/**
 * A snapshot [ScreenObserver.readBack] registered, with [topApplication] and [topUnreadable] of
 * the same read ([WindowFacts]).
 */
internal class ReadBack(
    val snapshot: ScreenSnapshot,
    val topApplication: String?,
    val topUnreadable: Boolean,
)

/**
 * The display just before an action: the fresh [read] and the [fingerprint] of its projection at
 * [detail] (refs left out by the analyzer); [started] is when the action began, on the port's
 * clock ([AndroidScreen.Options.clock]), before this read.
 */
internal class Baseline(
    val read: TreeRead,
    val detail: SnapshotDetail,
    val fingerprint: String,
    val started: TimeMark,
) {
    /** Effect of the action that led from this baseline to [after]. */
    fun effectOf(after: ScreenSnapshot): ActionOutcome.Effect =
        when {
            after.pkg != null && after.pkg != read.pkg -> ActionOutcome.Effect.NEW_APP
            after.fingerprint != fingerprint -> ActionOutcome.Effect.CHANGED
            else -> ActionOutcome.Effect.NO_CHANGE
        }
}

/** Outcomes that do not depend on the run. */
internal object Outcomes {
    /** The device-side guard against operating this app's own UI. */
    val OWN_UI: ActionOutcome =
        ActionOutcome(
            ActionOutcome.Status.Refused("PhoneAgent does not operate its own screens"),
            ActionOutcome.Effect.UNKNOWN,
        )

    /** The planned element was not found again, for [reason]; nothing was done. */
    fun stale(reason: ActionOutcome.StaleReason): ActionOutcome =
        ActionOutcome(ActionOutcome.Status.StaleRef(reason), ActionOutcome.Effect.UNKNOWN)

    /** Not attempted, or attempted without effect, for [reason] (English, for the model). */
    fun failed(reason: String): ActionOutcome =
        ActionOutcome(ActionOutcome.Status.Failed(reason), ActionOutcome.Effect.UNKNOWN)
}
