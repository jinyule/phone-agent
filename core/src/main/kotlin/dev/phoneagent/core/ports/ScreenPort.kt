package dev.phoneagent.core.ports

import dev.phoneagent.core.ids.SnapshotId
import kotlinx.serialization.Serializable

/**
 * Reads and drives one surface (phase1 §3.3). The same implementation serves the main display and
 * agent displays, parameterized by [surface].
 *
 * Failure contract: expected per-action failures are values in [ActionOutcome]; a surface that
 * cannot be used at all throws [ScreenUnavailableException]. Methods are cancellable; a cancelled
 * [act] may or may not have reached the device, and the call's result says so for each way it can
 * end (the call has its `tool/started`): a stop gives CANCELLED with a text that it may have taken
 * effect and must be observed first; the call's timeout gives TIMEOUT, likewise; a crash leaves no
 * result, and repair writes OUTCOME_UNKNOWN.
 * Calls are serialized by the caller: the screen is a shared resource. A run makes at most one
 * call at a time, also through tools that are `Tool.concurrencySafe` (that flag does not allow two
 * calls into one port at once; a reply's first tool call runs, the others are skipped). A host
 * whose surfaces outlive a run, so that a call of a run given up at its stop deadline may still be
 * under way, keeps later calls out of that surface itself (the app leases each display).
 *
 * Every snapshot it gives, read back after an action or a launch and read for an action's check
 * included, says which texts of its elements it cut, with a digest of each whole text
 * ([ScreenSnapshot.cut]), and which windows it read in part ([ScreenSnapshot.partialWindows]). The
 * digests are keyed with a key of the port's own, made with it and held in its memory alone: not
 * logged, not written, not sent; equal texts have equal digests on the screens one port reads, and
 * on another port's they differ.
 */
@JvmDefaultWithoutCompatibility // Only Kotlin implements it: no bridge class for older callers.
public interface ScreenPort {
    /** The display this port drives. */
    public val surface: SurfaceRef

    /** Observes the surface now, at [SnapshotOptions.detail]; the snapshot's `detail` says so. */
    public suspend fun snapshot(options: SnapshotOptions = SnapshotOptions()): ScreenSnapshot

    /**
     * Performs [action]. When [on] is given, element refs are resolved against that snapshot and
     * re-matched against a fresh tree first; a target that no longer matches yields
     * [ActionOutcome.Status.StaleRef] with its [ActionOutcome.StaleReason] without touching the
     * device.
     *
     * [judged] is the snapshot the policy allowed the action on, when the caller knows it; `null`
     * when it does not, or the policy judged no screen. The runtime always passes it (phase1 §3.8).
     * It has no default, so that no caller leaves it out unawares: a tool passes `null`, which the
     * runtime replaces, and so do callers outside the Gate (tests, debug self-checks).
     * It is not recorded; the log gives it from the Allow the call's `tool/started` names. When
     * that Allow is the call's first verdict, it is that verdict's `PolicyContext.screen`: the
     * newest screen recorded before it, as the policy context derives it. Else the call was
     * approved, and it is the `screen/snapshot` recorded under the call between the Allow and the
     * verdict before it (the re-check's S'), or `null` when no S' was read.
     *
     * [check] is asked once the port has read the display for the action and found nothing stale,
     * before anything reaches the device: with that read registered as a snapshot of this port
     * (its own id, refs carried as for any snapshot, read at the detail of the screen the action was
     * planned on). The action is made only when it answers `true`; else nothing is done and the
     * outcome is [ActionOutcome.Status.StaleRef] with [ActionOutcome.StaleReason.REJUDGED], that read
     * as its `after` and no diff. It is asked at most once per call of [act], and not at all when
     * the action is stale, refused or not attempted before it. A target by ref is the element of
     * that read with the very ref the action names; when the read gives the element found again
     * another ref, the action is stale (MOVED) and [check] is not asked. When [check] throws,
     * nothing is done and the exception goes on; when it answers `true` after the call of [act] was
     * cancelled, nothing is done either and the cancellation goes on. The port asks it with how it
     * found what a touch at a point reaches ([ActionCheck.proceed] with a [TouchMatch]): [TouchMatch.DIGITS_ONLY] only
     * when that touch is stale (MOVED) by the pairing alone and not once the digits of the labels
     * of its window outside lists are left out; [TouchMatch.EXACT] for every other action. Like
     * [judged] it has no default: the runtime
     * always passes its own (phase1 §3.8), and every other caller passes [ActionCheck.UNCHECKED].
     */
    public suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome

    /**
     * What [act] would end with for [action], planned [on] a snapshot and allowed on [judged] (as
     * [act] takes them), were the display to stay as it is now, when the port finds that before it
     * would ask its check: the [ActionOutcome.StaleReason] of the [ActionOutcome.Status.StaleRef] it
     * would give without touching the device. `null` when [act] would go on to ask its check, or
     * end otherwise (made, failed, refused, on this app's UI), or the port cannot tell, as a port
     * that does not override this. Never [ActionOutcome.StaleReason.REJUDGED].
     *
     * The runtime asks it before it shows a confirmation card for the action, so that the user is
     * not asked to approve what the port would not make (phase1 §3.8). A port may read the display
     * for it, as [act] does first; nothing reaches the device, no snapshot is registered (no id is
     * taken, refs are not carried) and nothing of the screen is returned. What a port learns of the
     * display's parameters meanwhile (`TouchSurface.gestureSampleMs`) it may keep, and later
     * snapshots then say it. It throws only as [snapshot] does ([ScreenUnavailableException]), and
     * is cancellable.
     */
    public suspend fun staleBeforeCheck(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
    ): ActionOutcome.StaleReason? = null

    /** Opens [target] on this surface. */
    public suspend fun launch(target: LaunchTarget): ActionOutcome

    /**
     * Captures a frame scaled so that its longer edge is at most [maxEdge] pixels. Returns `null`
     * when the surface cannot be captured (e.g. FLAG_SECURE).
     *
     * With [som], Set-of-Mark boxes are drawn for the elements of the latest snapshot this port
     * returned from [snapshot], labelled with their refs, so the labels match that snapshot's screen
     * format. Without such a snapshot, or when the boxes cannot be placed, the frame is returned
     * without boxes and `Frame.som` is `false`. Only the runtime captures, between two snapshots
     * (`ToolContext.framedSnapshot`): it records the first one's id in `screen/frame.snapshotId`
     * and keeps the frame only when the second one matches it.
     */
    public suspend fun frame(
        maxEdge: Int = DEFAULT_FRAME_EDGE,
        som: Boolean = false,
    ): Frame?

    /**
     * Suspends until the surface changes or [timeoutMs] elapses (event-driven, no polling);
     * returns whether a change was seen.
     */
    public suspend fun awaitChange(timeoutMs: Long): Boolean

    /** Shared defaults. */
    public companion object {
        /** Longest frame edge sent to models (model-layer §3.3: ≤ 1280). */
        public const val DEFAULT_FRAME_EDGE: Int = 1280
    }
}

/**
 * What a [ScreenPort] asks, in [ScreenPort.act], before it makes an action: whether the action may
 * be made on [proceed]'s read, the display as the port read it for that action. The runtime answers
 * by judging the call again on that read (phase1 §3.8 "执行前重新裁定").
 */
@JvmDefaultWithoutCompatibility // Only Kotlin implements it: no bridge class for older callers.
public fun interface ActionCheck {
    /**
     * Whether the action may be made now, [read] being the display as the port read it for it, and
     * what the action aims at found on it exactly ([TouchMatch.EXACT]).
     */
    public suspend fun proceed(read: ScreenSnapshot): Boolean

    /**
     * Whether the action may be made now, [read] being the display as the port read it for it, and
     * [match] how what the action aims at was found on it: the one the port asks. Only an exact
     * match is let through here, as [proceed] answers it; a check that judges a looser one
     * overrides this.
     */
    public suspend fun proceed(
        read: ScreenSnapshot,
        match: TouchMatch,
    ): Boolean = match == TouchMatch.EXACT && proceed(read)

    /** The answer of callers that judge nothing: tools (the runtime replaces it), tests, debug self-checks. */
    public companion object {
        /** Lets every action through whose aim was found exactly. */
        public val UNCHECKED: ActionCheck = ActionCheck { true }
    }
}

/**
 * How a screen port found, on its read for an action, what a touch at a point reaches
 * ([ActionCheck.proceed]): by the pairing that carries refs ([EXACT]), or only once the digits of
 * the labels around it in its window, outside lists, were left out ([DIGITS_ONLY]: a clock, a
 * countdown, a counter changed there, nothing else).
 */
@Serializable
public enum class TouchMatch {
    /** Found as the pairing finds it. */
    EXACT,

    /** Found only with the digits of its window's labels outside lists left out. */
    DIGITS_ONLY,
}

/**
 * What [ScreenPort.snapshot] collects.
 *
 * @property detail how many elements to keep.
 * @property ocr allow OCR when the tree quality is not [TreeQuality.GOOD].
 */
@Serializable
public data class SnapshotOptions(
    val detail: SnapshotDetail = SnapshotDetail.BRIEF,
    val ocr: Boolean = true,
)

/** Snapshot detail level (`phone_observe detail`). */
@Serializable
public enum class SnapshotDetail {
    /** Elements worth acting on, folded to the screen-format budget. */
    BRIEF,

    /** Every element. */
    FULL,
}
