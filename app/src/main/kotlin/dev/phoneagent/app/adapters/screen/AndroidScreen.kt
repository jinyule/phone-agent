package dev.phoneagent.app.adapters.screen

import android.accessibilityservice.AccessibilityService
import android.util.Log
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.policy.rules.PolicyTuning
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotAnalyzer
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.TimeSource

/**
 * [ScreenPort] over the accessibility service, keyed by [surface]'s display id. On the agent
 * display ([SurfaceKind.AGENT]), [Actuator] sends touches only through [Options.injector], HOME
 * fails, and typing skips the service's input connection. See `docs/design/phase1-architecture.md`
 * §3.3.
 *
 * - snapshots read the display's windows ([ScreenReader]); ids come from [Options.snapshotIds],
 *   refs are carried from screen to screen ([RefCarrier]), quality and fingerprint come from the
 *   [SnapshotAnalyzer];
 * - actions re-read the tree first and find ref targets again with the same identity ([RefMatcher]):
 *   on the screen the action was planned on and, when the policy allowed it on another (`judged`,
 *   the re-check's S′ after an approval), on that one too, which must give the same element and,
 *   for a press, the same element to press ([JudgedScreen]); a target that no longer matches yields
 *   `StaleRef` with its [ActionOutcome.StaleReason] without touching the device (the log gets the
 *   reason, the ref and the screen ids only);
 * - an action nothing found stale is judged again before it is made: the read it began with is
 *   registered as a snapshot and given to `act`'s check, and it is made only when the check lets it
 *   ([ActionRun]);
 * - after an action the display settles on accessibility events ([ChangeWatch]) and is read back
 *   at the detail of the screen the action was based on;
 * - on the agent display a snapshot or read-back that finds no window is read again for a while,
 *   and says so if none shows ([ScreenObserver], `ScreenFlag.NO_WINDOW`);
 * - nothing here touches this app's own windows (`Refused`);
 * - FLAG_SECURE (API 34+): before every frame the top application window is captured alone; a
 *   window holding secure content gives no frame and is remembered ([SecureWindows]), so its
 *   snapshots carry `ScreenFlag.SECURE`; every read captures a remembered window again, so the
 *   flag goes once the window can be captured. What to do about it is PolicyEngine's call. Below API 34
 *   secure content is **not detected**: frames come back with it blacked out and snapshots never
 *   carry `SECURE`.
 *
 * Calls are serialized by the caller (ScreenPort contract). Every read of the display (a
 * snapshot, the read before an action or a launch and its read back, the extra read after a tap
 * or ENTER, the look at the windows before a frame) is made in the port's own scope
 * ([IsolatedReads]), which [close] cancels: a call whose caller stops waiting (a timeout, a stop)
 * ends then, also while a blocking call of the read has not returned, and that read registers
 * nothing; the port's next read waits for it to end. Other blocking calls an action makes between
 * its reads (a look at the windows just before a touch, at the focused field before ENTER) are
 * made in the call and hold it until they return.
 *
 * @param connection the current accessibility connection, `null` while it is off.
 */
@Suppress("TooManyFunctions") // One override per ScreenPort member, and the steps act shares with its question.
internal class AndroidScreen(
    override val surface: SurfaceRef,
    private val connection: () -> ScreenHost?,
    system: ScreenSystem,
    analyzer: SnapshotAnalyzer,
    private val options: Options = Options(),
) : ScreenPort,
    AutoCloseable {
    /**
     * Construction options.
     *
     * @property timings waits and gesture durations.
     * @property snapshotIds source of snapshot ids, unique within the task (seed it when resuming).
     * @property injector privileged input: the last fallback on the main display, the only touch
     *   input on the agent display. It is `null` without the helper.
     * @property io dispatcher for the blocking accessibility calls. It must go on running other
     *   coroutines while one of its threads is held by a blocked read (more than one thread, as
     *   `Dispatchers.IO` has): a call resumes on it, so a call whose caller stopped waiting would
     *   otherwise wait for the blocked call to return.
     * @property tuning the policy's tuning, the very one the assembly gives its policy
     *   (`ProductConfig.tuning`), so the port judges a swipe by what the policy judged it by: its
     *   press rules ([PolicyTuning.press]; a swipe on the main display is not made when the display
     *   now samples more slowly than they allowed for, [GestureSamples.slowerThan]), and how many
     *   cells either way of a swipe's start a touch may go down in on a screen that does not say
     *   how its display takes touches, when whether the swipe presses there is asked of that screen
     *   ([PolicyTuning.unknownReachCells], [NamedScreens.presses]). Its values are checked when it
     *   is built.
     * @property clock what an action's [ScreenTimings.lateDeadlineMs] is measured on.
     * @property digests what the port digests the texts it cut with
     *   ([ScreenSnapshot.cut][dev.phoneagent.core.ports.ScreenSnapshot.cut]); `null`, as it is
     *   but in tests, for digests under a key of the port's own, made with it
     *   ([TextDigests.random]).
     */
    @Suppress("LongParameterList") // Each a part of the port a test sets alone.
    class Options(
        val timings: ScreenTimings = ScreenTimings(),
        val snapshotIds: () -> SnapshotId = sequentialSnapshotIds(),
        val injector: InputInjector? = null,
        val io: CoroutineDispatcher = Dispatchers.IO,
        val tuning: PolicyTuning = PolicyTuning(),
        val clock: TimeSource = TimeSource.Monotonic,
        val digests: TextDigests? = null,
    )

    /** The policy's tuning the port judges swipes by ([Options.tuning]). */
    val tuning: PolicyTuning get() = options.tuning

    private val displayId = surface.displayId
    private val parts = portParts(surface, system, analyzer, options)

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot =
        withContext(this.options.io) {
            val host = host()
            parts.observer.observe(host, geometry(host), options.detail)
        }

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome =
        withContext(options.io) {
            when (val prepared = prepared(action, on, judged, check)) {
                is Prepared.Ended -> prepared.outcome
                is Prepared.Aimed -> prepared.run.perform(action, prepared.aim)
            }
        }

    /**
     * Reads the display as [act] does first and takes the steps it takes before it asks its check
     * ([prepared], [ActionRun.staleBeforeCheck]): the reason of a stale outcome found there. No
     * snapshot is registered and nothing reaches the device.
     */
    override suspend fun staleBeforeCheck(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
    ): ActionOutcome.StaleReason? =
        withContext(options.io) {
            val reason =
                when (val prepared = prepared(action, on, judged, ActionCheck.UNCHECKED)) {
                    is Prepared.Ended -> (prepared.outcome.status as? ActionOutcome.Status.StaleRef)?.reason
                    is Prepared.Aimed -> prepared.run.staleBeforeCheck(action, prepared.aim)
                }
            // Only the screen ids and the reason: nothing of what the screen shows.
            reason?.also { Log.i(TAG, "an action planned on $on${allowedOn(on, judged)} would be stale: $it") }
        }

    /**
     * [act]'s first steps: reads the display (its baseline), finds the action's target there
     * ([Aims.resolve]) and makes sure an element keeps its ref ([numberedOtherwise]); what the
     * action ends with when one of them ends it, else its run, to be made with [check].
     */
    private suspend fun prepared(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): Prepared {
        val started = options.clock.markNow()
        val host = host()
        val geometry = geometry(host)
        val planned = on?.let(parts.observer.history::get)
        val allowed = JudgedScreen.of(on, judged, parts.observer.history)
        // The screen the action was planned on; only without one named, the latest. A named
        // screen that was forgotten gives no diff rather than a diff against another screen.
        val base = if (on == null) parts.observer.history.newest() else planned
        val baseline = parts.observer.baseline(host, geometry, base?.detail ?: SnapshotDetail.BRIEF, started)
        if (action is UiAction.SetWheel) {
            return Prepared.Ended(
                Outcomes.failed("set_wheel is not supported on this screen yet"),
            )
        }
        val screens = NamedScreens(on, planned, allowed)
        val presses = pressesOf(action, screens, parts, baseline, geometry)
        return when (val resolved = Aims.resolve(action, presses, screens, baseline.read, geometry)) {
            is Resolution.Aimed -> {
                val judgedOn = (allowed as? JudgedScreen.Other)?.observed?.snapshot ?: planned?.snapshot
                val run = ActionRun(parts, host, geometry, baseline, base?.snapshot, judgedOn, check)
                numberedOtherwise(resolved.aim, baseline)?.let(Prepared::Ended) ?: Prepared.Aimed(run, resolved.aim)
            }

            is Resolution.Stale -> {
                // Only the ref or the point, the screen id and the reason: nothing of what the screen shows.
                val what = targetOf(action)?.let(::named)
                Log.i(TAG, "$what planned on $on${allowedOn(on, judged)} is stale: ${resolved.reason}")
                Prepared.Ended(Outcomes.stale(resolved.reason))
            }

            is Resolution.Invalid -> {
                Prepared.Ended(Outcomes.failed(resolved.reason))
            }
        }
    }

    /** What [prepared] leaves: the action's outcome, or its [run] aimed at [aim]. */
    private sealed interface Prepared {
        class Ended(
            val outcome: ActionOutcome,
        ) : Prepared

        class Aimed(
            val run: ActionRun,
            val aim: Aim,
        ) : Prepared
    }

    /**
     * Stale (MOVED) when [aim] is an element that the read the action is made on ([baseline]),
     * registered, would number otherwise than the ref it was planned by: that read is judged again
     * by the ref the call names (`ScreenPort.act`'s check), so it must be this element's. `null`
     * otherwise. Nothing is registered.
     */
    private fun numberedOtherwise(
        aim: Aim,
        baseline: Baseline,
    ): ActionOutcome? {
        val element = aim as? Aim.AtElement ?: return null
        val ref = parts.observer.refsOf(baseline.read)[baseline.read.elements.indexOf(element.element)]
        return if (ref == element.planned.ref) {
            null
        } else {
            // Only refs and screen ids: nothing of what the screen shows.
            val planned = "@${element.planned.ref} planned on ${element.planned.on}"
            Log.i(TAG, "$planned is stale: MOVED (the read it is made on gives @$ref)")
            Outcomes.stale(ActionOutcome.StaleReason.MOVED)
        }
    }

    /** This port's [DeviceChecks]. */
    val deviceChecks: DeviceChecks = DeviceChecks()

    /**
     * What this port's kept snapshots and its system say, for checks on the device and for tests;
     * not a part of the screen.
     */
    inner class DeviceChecks internal constructor() {
        /**
         * Id of the window snapshot [id]'s package and activity come from, as the same read found
         * it (the top-most application window whose package could be read, [TreeRead.topWindow]),
         * so a caller can tell that window's elements ([dev.phoneagent.core.ports.UiElement.window])
         * from those of other windows on the display; `null` when there is none or [id] is no
         * longer kept.
         */
        fun topWindowOf(id: SnapshotId): Int? =
            parts.observer.history
                .get(id)
                ?.topWindow

        /**
         * The view id (the part after `:id/`) of element [ref] of snapshot [id], as the read that
         * found it had it ([ElementIdentity.resourceId]); `null` when the element has none, [id] is
         * no longer kept or has no such element.
         */
        fun resourceIdOf(
            id: SnapshotId,
            ref: ElementRef,
        ): String? =
            parts.observer.history
                .get(id)
                ?.tree
                ?.firstOrNull { it.ref == ref }
                ?.identity
                ?.resourceId

        /**
         * How many text fields with view id [resourceId] (the part after `:id/`) the read of
         * snapshot [id] walked in window [window]: those it shows, and those it left out too (not
         * visible to the user, alike to another); `null` when [id] is no longer kept.
         */
        fun fieldsWithResourceId(
            id: SnapshotId,
            window: Int,
            resourceId: String,
        ): Int? =
            parts.observer.history.get(id)?.tree?.count {
                val identity = it.identity
                identity.window == window && identity.role == ElementRole.INPUT && identity.resourceId == resourceId
            }

        /**
         * Whether [className] is an activity of [packageName], as this port tells a window-state
         * event of an activity from one of a dialog or a pane ([ScreenSystem.isActivity]).
         */
        fun isActivity(
            packageName: String,
            className: String,
        ): Boolean = parts.system.isActivity(packageName, className)
    }

    override suspend fun launch(target: LaunchTarget): ActionOutcome =
        withContext(options.io) {
            val host = host()
            LaunchRun(parts, host, geometry(host), base = parts.observer.history.newest()).launch(target)
        }

    override suspend fun frame(
        maxEdge: Int,
        som: Boolean,
    ): Frame? {
        require(maxEdge > 0) { "maxEdge must be > 0, got $maxEdge" }
        return withContext(options.io) {
            val host = host()
            geometry(host)
            val waitMs = options.timings.screenshotWaitMs
            // The look at the windows is made off the call, as a read is ([IsolatedReads]).
            val top = parts.reads.read { ScreenReader.topApp(host.windowsOn(displayId))?.first?.id }
            if (parts.observer.secure.probe(host, top)) return@withContext null
            // Set-of-Mark boxes arrive with OCR in M3; until then no box is placed and the frame
            // says som = false, as ScreenPort.frame has it for boxes that cannot be placed.
            when (val shot = screenshotWithin(waitMs) { host.screenshot(displayId) } ?: TIMED_OUT) {
                is Screenshot.Captured -> {
                    try {
                        FrameEncoder.encode(shot.bitmap, maxEdge)
                    } finally {
                        shot.bitmap.recycle()
                    }
                }

                Screenshot.Secure -> {
                    null
                }

                is Screenshot.Failed -> {
                    unavailableIfDisplayGone(displayId, shot.code)
                }
            }
        }
    }

    override suspend fun awaitChange(timeoutMs: Long): Boolean {
        require(timeoutMs >= 0) { "timeoutMs must be >= 0, got $timeoutMs" }
        val host = host()
        return ChangeWatch.watching(host.events, displayId, options.timings) { watch ->
            // Subscribed first, so nothing is missed while the bars are looked up.
            watch.ignore(withContext(options.io) { systemBarsOf(host) })
            watch.awaitSettled(timeoutMs)
        }
    }

    private fun systemBarsOf(host: ScreenHost): Set<Int> {
        val geometry = geometry(host)
        return host
            .windowsOn(displayId)
            .filter { ScreenReader.isSystemBar(it, geometry, parts.system.ownPackage) }
            .map { it.id }
            .toSet()
    }

    /** Whether [close] was called. */
    val closed: Boolean get() = parts.reads.closed

    /**
     * Ends the port: later taps and ENTERs get no extra read, and a read is made in the call that
     * asks for it. Called only once the port's last call returned (its task is forgotten): a read
     * still blocked in a call then was given up and cancelled by the call that made it; it ends
     * once the blocked call returns, makes no other, and registers nothing ([IsolatedReads.close]).
     */
    override fun close() {
        parts.reads.close()
    }

    private fun host(): ScreenHost =
        connection() ?: throw ScreenUnavailableException("the accessibility service is not connected")

    private fun geometry(host: ScreenHost): DisplayGeometry {
        val size = host.displaySize(displayId) ?: throw ScreenUnavailableException("display $displayId does not exist")
        val geometry = DisplayGeometry(size.width, size.height, host.touchOf(displayId, size))
        // On the main display, the touch says the slowest sample of a gesture seen (GestureSamples).
        return parts.samples.sampled(host, displayId, geometry)
    }

    internal companion object {
        /** Log tag of the screen port. */
        const val TAG = "PhoneAgentScreen"

        /** What a screenshot that did not come in time counts as. */
        private val TIMED_OUT = Screenshot.Failed(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)

        /** Snapshot ids `s1`, `s2`, … starting at [first]. */
        fun sequentialSnapshotIds(first: Long = 1): () -> SnapshotId {
            val next = AtomicLong(first)
            return { SnapshotId("s${next.getAndIncrement()}") }
        }

        /** How a log line names [target]: `@ref`, or `(x,y)` for a point. */
        private fun named(target: Target): String =
            when (target) {
                is Target.Ref -> "@${target.ref}"
                is Target.Point -> "(${target.x},${target.y})"
            }

        /** " (allowed on [judged])" for a log line, when the policy judged another screen than [on]. */
        fun allowedOn(
            on: SnapshotId?,
            judged: SnapshotId?,
        ): String = judged?.takeIf { it != on }?.let { " (allowed on $it)" }.orEmpty()
    }
}

/**
 * The presses [action] may make at a point, to be checked there before it is made: a tap's,
 * and those of a swipe that presses where it starts on one of [screens] or on [baseline]'s
 * read, as the policy judges it ([NamedScreens.presses], by [parts]); none for other actions.
 */
private fun pressesOf(
    action: UiAction,
    screens: NamedScreens,
    parts: PortParts,
    baseline: Baseline,
    geometry: DisplayGeometry,
): Set<Press> =
    when (action) {
        is UiAction.Tap -> {
            setOf(if (action.long) Press.LONG else Press.SHORT)
        }

        is UiAction.Swipe -> {
            screens.presses(action, parts, baseline, geometry)
        }

        is UiAction.Type, is UiAction.Scroll, is UiAction.Key, is UiAction.SetWheel -> {
            emptySet()
        }
    }

/** No frame of [displayId], whose screenshot failed with [code]; thrown when the display is gone. */
private fun unavailableIfDisplayGone(
    displayId: Int,
    code: Int,
): Frame? {
    if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY) {
        throw ScreenUnavailableException("display $displayId cannot be captured")
    }
    return null
}

/**
 * The parts of one port of [surface]: its observer captures through the very [PortParts.reads]
 * the port's other reads are made in, so they all share its one place, and digests the texts it
 * cut with [AndroidScreen.Options.digests], else under a key made here, for this port alone.
 */
internal fun portParts(
    surface: SurfaceRef,
    system: ScreenSystem,
    analyzer: SnapshotAnalyzer,
    options: AndroidScreen.Options,
): PortParts {
    val reads = IsolatedReads(options.io)
    val observer =
        ScreenObserver(
            surface,
            system,
            analyzer,
            options.snapshotIds,
            SnapshotHistory(options.timings.snapshotsKept),
            options.timings,
            isolate = { reads.read(it) },
            digests = options.digests ?: TextDigests.random(),
        )
    return PortParts(surface, system, analyzer, observer, options, reads)
}
