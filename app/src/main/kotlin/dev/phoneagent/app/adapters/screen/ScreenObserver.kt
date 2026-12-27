package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
 *
 * Each read it registers, and each read before an action ([readBack], [baseline]), is captured
 * through [isolate], which the port makes off the call ([IsolatedReads.read]): a caller that stops
 * waiting does not wait for a blocking call of the read, and what the read finds then is not
 * registered. [capture] itself is made where it is called.
 *
 * Each snapshot says which texts of the elements it shows the read cut, with their [digests]
 * ([ScreenSnapshot.cut]), and which windows the read walked in part ([ScreenSnapshot.partialWindows]).
 */
@Suppress("LongParameterList") // The surface and its system, ids, history, timings, where reads are made, digests.
internal class ScreenObserver(
    private val surface: SurfaceRef,
    private val system: ScreenSystem,
    private val analyzer: SnapshotAnalyzer,
    private val snapshotIds: () -> SnapshotId,
    val history: SnapshotHistory,
    private val timings: ScreenTimings,
    private val isolate: suspend (read: suspend () -> Capture) -> Capture,
    private val digests: TextDigests,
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
    ): ReadBack = register(isolate { capture(host, geometry) }, detail)

    /**
     * Reads the display (again while the agent display shows no window, see the class comment):
     * every blocking call of a read, and nothing registered. Read [beforeAction], it is read once
     * and no window is captured again. A top window marked secure, the one
     * the read found on top ([TreeRead.topWindow]), is captured again here ([SecureWindows.look]),
     * the request included, last: the activity and the flags are taken first, as close to the
     * read of the tree as can be, not after the wait for that capture. What that capture found is
     * kept in the result. Reads [secure] but
     * changes nothing of this observer, so a capture that is given up may still run on another
     * thread once its caller stopped waiting (the port's next read waits for it to end,
     * [IsolatedReads]); what it found is then dropped ([register] is not called).
     *
     * Cancelled, it makes no more blocking calls: right before each one that follows another
     * without a suspension between them, it checks whether it is cancelled, and stops there. The
     * checks come before each query of a window's root, of a node's child (in the walk, and among
     * the descendants that name a clickable container without a label of its own) and of the
     * nodes labelling a text field ([ScreenReader.read]), each lookup of whether a class is an
     * activity, the lookup of the picker packages, asking whether the device is locked, and the
     * request of that capture (whose answer is waited for in a suspension). So a check comes
     * before each call this app makes into the platform, but for two steps that make more than one
     * in a row, without a check between them: the picker lookup, the first time it is made (it
     * resolves several intents), and asking whether the device is locked (the keyguard, then the
     * power manager). One call of the platform's API may also make more than one request of the
     * system inside the framework, where this app cannot check between them: on API 36, the query
     * of the nodes labelling a text field queries each of them; the query of a child that is the
     * root of an embedded view hierarchy (a leashed child, such as what a SurfaceView embeds) asks
     * for that hierarchy's window, then, unless the node is cached, for the node. A call it is
     * blocked in is not ended: it stops at the next check once that call returns.
     */
    suspend fun capture(
        host: ScreenHost,
        geometry: DisplayGeometry,
        beforeAction: Boolean = false,
    ): Capture {
        val context = currentCoroutineContext()
        val going = { context.ensureActive() }
        val start = system.uptimeMs()
        var read = readTree(host, geometry, going)
        var paused = 0L
        var waited = system.uptimeMs() - start
        val waits = !beforeAction && agentDisplay
        while (waits && read.noWindow && waited < timings.noWindowWaitMs) {
            val pause = min(timings.noWindowPollMs, timings.noWindowWaitMs - waited)
            delay(pause)
            paused += pause
            read = readTree(host, geometry, going)
            // The pauses alone count where the clock does not move with them (virtual time).
            waited = max(paused, system.uptimeMs() - start)
        }
        // What the snapshot says besides the tree is taken right after it, before the capture's wait.
        val activity = activityOf(host, read, going)
        val flags = flagsOf(read, going)
        // A consumer may skip frames of SECURE screens, so the mark is checked here, not only by frame().
        val recheck = read.topWindow?.takeIf { !beforeAction && it in secure }
        val rechecked =
            recheck?.let {
                going()
                secure.look(host, it)
            }
        return Capture(geometry, read, activity, flags, recheck, rechecked)
    }

    /**
     * Registers [capture] as a new snapshot at [detail], which says how the display takes touches
     * ([DisplayGeometry.touch]); refs carry over from the latest one. The mark of the window
     * [capture] captured again changes as that capture found ([Capture.rechecked]), then the
     * snapshot's id, its refs and [history]: all here, without a blocking call or a suspension.
     */
    fun register(
        capture: Capture,
        detail: SnapshotDetail,
    ): ReadBack {
        val read = capture.read
        val found = capture.rechecked
        if (capture.recheck != null && found != null) secure.mark(capture.recheck, found)
        val carried = RefCarrier.carry(history.newest()?.tree, read.nodes, lastRef)
        lastRef = carried.lastUsed
        val elements = read.project(carried.refs, detail)
        val flags =
            if (read.topWindow?.let { it in secure } ==
                true
            ) {
                setOf(ScreenFlag.SECURE) + capture.flags
            } else {
                capture.flags
            }
        val snapshot =
            ScreenSnapshot(
                id = snapshotIds(),
                surface = surface,
                pkg = read.pkg,
                activity = capture.activity,
                elements = elements,
                ocr = null,
                quality = analyzer.quality(elements, surface, flags),
                flags = flags,
                fingerprint = analyzer.fingerprint(read.pkg, capture.activity, elements, ocr = null),
                detail = detail,
                touch = capture.geometry.touch,
                packageActivity = capture.packageActivity,
                cut = read.cut(carried.refs, detail, digests::of),
                partialWindows = read.partial,
                lists = read.lists(carried.refs, detail),
            )
        history.put(Observed(snapshot, detail, carried.tree, read.touchWindows, read.topWindow))
        return ReadBack(snapshot, read.topApplication, read.topUnreadable)
    }

    /**
     * Reads the display before an action or a launch, keeping what the effect is judged against:
     * the screen as [detail] shows it, which is also the detail of the read after it; [started] is
     * when it began. A [capture] with its activity and flags, made once, without waiting for a
     * window to show and without capturing again a window marked secure (its mark is as it was):
     * not registered here. An action
     * registers it ([refsOf], [register]) only when it is about to be made, so it can be judged
     * again on it.
     */
    suspend fun baseline(
        host: ScreenHost,
        geometry: DisplayGeometry,
        detail: SnapshotDetail,
        started: TimeMark = TimeSource.Monotonic.markNow(),
    ): Baseline {
        val capture = isolate { capture(host, geometry, beforeAction = true) }
        val read = capture.read
        val fingerprint = analyzer.fingerprint(read.pkg, capture.activity, read.provisional(detail), ocr = null)
        return Baseline(capture, detail, fingerprint, started)
    }

    /**
     * The refs [register] would give the elements of [read] now (in the order of
     * [TreeRead.elements]), carried from the latest snapshot; nothing is registered.
     */
    fun refsOf(read: TreeRead): List<ElementRef> = RefCarrier.carry(history.newest()?.tree, read.nodes, lastRef).refs

    /** The flags of [read] but [ScreenFlag.SECURE], which [register] adds; [going] is called before each lookup. */
    private fun flagsOf(
        read: TreeRead,
        going: () -> Unit,
    ): Set<ScreenFlag> =
        buildSet {
            if (read.keyboard) add(ScreenFlag.KEYBOARD)
            going()
            if (read.pkg != null && read.pkg in system.pickerPackages()) add(ScreenFlag.SYSTEM_PICKER)
            going()
            if (system.locked()) add(ScreenFlag.LOCKED)
            // Called by capture after its reads again: no window here is no window to the end of the wait.
            if (agentDisplay && read.noWindow) add(ScreenFlag.NO_WINDOW)
        }

    /**
     * The windows of this display in [host] read with [ScreenTimings.nodeBudget] node queries,
     * [going] as [ScreenReader.read] calls it.
     */
    private fun readTree(
        host: ScreenHost,
        geometry: DisplayGeometry,
        going: () -> Unit,
    ): TreeRead =
        ScreenReader.read(host.windowsOn(surface.displayId), geometry, system.ownPackage, timings.nodeBudget, going)

    /**
     * The activities of [read]: its top window's own ([TreeRead.topWindow]), by the latest
     * window-state change that window sent naming an activity of [read]'s package, and the
     * package's on this display, by its latest such change from any window; `null` where there is
     * none. A top window whose own changes name no activity (a dialog, a popup) or were not seen
     * (no longer kept, or sent without a window id) has none of its own: it does not take the
     * activity of another window. Changes are looked at newest first, until the top window's own
     * is found; once the package's is, only the top window's changes are looked up. [going] is
     * called before each lookup of whether a class is an activity.
     */
    private fun activityOf(
        host: ScreenHost,
        read: TreeRead,
        going: () -> Unit,
    ): TopActivity {
        val pkg = read.pkg ?: return TopActivity(null, null)
        val top = read.topWindow
        val onTop = { window: Int -> window != A11yEvent.NO_WINDOW && window == top }
        var latest: String? = null
        val own =
            host
                .recentWindowStates(surface.displayId)
                .asSequence()
                .filter { it.packageName == pkg }
                .mapNotNull { event -> event.className?.let { event.windowId to it } }
                // Another window's change could only name the package's activity, found already.
                .filter { (window, _) -> latest == null || onTop(window) }
                .filter { (_, name) ->
                    going()
                    system.isActivity(pkg, name)
                }.onEach { (_, name) -> if (latest == null) latest = name }
                .firstOrNull { (window, _) -> onTop(window) }
                ?.second
        return TopActivity(own, latest)
    }
}

/**
 * The activity of a read's top window ([own]), and its package's latest one on the display when
 * that is another one ([ScreenSnapshot.packageActivity]), `null` when it is [own].
 */
internal class TopActivity(
    val own: String?,
    latest: String?,
) {
    val packageActivity: String? = latest.takeIf { it != own }
}

/**
 * One read of the display by [ScreenObserver.capture], not registered: the [read] at [geometry],
 * the [activity] of its top window by that window's own window-state change and the
 * [packageActivity] of the snapshot it makes (both `null` without an [activity][TopActivity]),
 * its [flags] but [ScreenFlag.SECURE], [recheck], the window captured again for that flag (the
 * read's top window, when it is marked secure), or `null`, and what that capture found
 * ([SecureWindows.look]: `null` when it tells nothing or none was made).
 */
internal class Capture(
    val geometry: DisplayGeometry,
    val read: TreeRead,
    activity: TopActivity?,
    val flags: Set<ScreenFlag>,
    val recheck: Int?,
    val rechecked: Boolean?,
) {
    val activity: String? = activity?.own
    val packageActivity: String? = activity?.packageActivity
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
 * The display just before an action: the fresh [capture], its [read], and the [fingerprint] of its
 * projection at [detail] (refs left out by the analyzer); [started] is when the action began, on
 * the port's clock ([AndroidScreen.Options.clock]), before this read.
 */
internal class Baseline(
    val capture: Capture,
    val detail: SnapshotDetail,
    val fingerprint: String,
    val started: TimeMark,
) {
    /** The tree of [capture]. */
    val read: TreeRead get() = capture.read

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
    /** The device-side guard against operating this app's own UI; the model is told a fixed text. */
    val OWN_UI: ActionOutcome = ActionOutcome(ActionOutcome.Status.OwnApp, ActionOutcome.Effect.UNKNOWN)

    /** The planned element was not found again, for [reason]; nothing was done. */
    fun stale(reason: ActionOutcome.StaleReason): ActionOutcome =
        ActionOutcome(ActionOutcome.Status.StaleRef(reason), ActionOutcome.Effect.UNKNOWN)

    /** Not attempted, or attempted without effect, for [reason] (English, for the model). */
    fun failed(reason: String): ActionOutcome =
        ActionOutcome(ActionOutcome.Status.Failed(reason), ActionOutcome.Effect.UNKNOWN)
}
