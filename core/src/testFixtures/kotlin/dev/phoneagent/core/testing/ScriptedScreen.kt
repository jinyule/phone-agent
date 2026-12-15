package dev.phoneagent.core.testing

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OcrLine
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement

/**
 * A [ScreenPort] that plays a script: [snapshot] returns the queued snapshots in order and then
 * keeps returning the last one, each with the detail it was asked for (`ScreenSnapshot.detail`);
 * actions and launches are recorded and answered with the queued outcomes, else "performed,
 * changed" with the next snapshot, as queued, as `after`. Shared by all core tests and by eval's
 * (the phone behind a JVM ToolServer); the replay screen of the regression harness builds on it.
 *
 * An action about to be made (its outcome, queued or not, is [ActionOutcome.Status.Ok]) first asks
 * `act`'s check, as a port must, on the next of [reads], else on the latest screen this port
 * returned (unchanged since it was read), as found by [match]; when the check says no, the action is stale (REJUDGED)
 * with that read as its screen after, and its outcome stays queued. Every read asked about is in
 * [checked].
 */
class ScriptedScreen(
    vararg snapshots: ScreenSnapshot,
    override val surface: SurfaceRef = SURFACE,
) : ScreenPort {
    private val snapshots = ArrayDeque(snapshots.toList())
    private val outcomes = ArrayDeque<ActionOutcome>()

    /** Every action with the snapshot it was planned on. */
    val actions = mutableListOf<Pair<UiAction, SnapshotId?>>()

    /** The snapshot every action was allowed on (`ScreenPort.act`'s `judged`), in order. */
    val judged = mutableListOf<SnapshotId?>()

    /** The reads the next actions are made on, in order (see the class comment). */
    val reads = ArrayDeque<ScreenSnapshot>()

    /**
     * How the next actions' aims are found on their reads, for the check; `null`: the check is
     * asked without it, as a port that does not tell matches asks.
     */
    var match: TouchMatch? = TouchMatch.EXACT

    /** Every read an action's check was asked on, in order. */
    val checked = mutableListOf<ScreenSnapshot>()

    /** The latest screen returned, as a snapshot or an outcome's `after`. */
    private var latest: ScreenSnapshot? = null

    /** Every launch. */
    val launches = mutableListOf<LaunchTarget>()

    /** The options of every [snapshot] call, in order (also those that threw). */
    val snapshotOptions = mutableListOf<SnapshotOptions>()

    /** Returned by [frame]. */
    var frame: Frame? = null

    /** The `maxEdge` and `som` of every [frame] call, in order. */
    val frameRequests = mutableListOf<Pair<Int, Boolean>>()

    /** Returned by [awaitChange]. */
    var changes: Boolean = true

    /** When set, [snapshot] throws [ScreenUnavailableException] with this message. */
    var unavailable: String? = null

    /**
     * What [staleBeforeCheck] answers, in order, one each time it is asked; `null` once none is left.
     */
    val staleAnswers = ArrayDeque<ActionOutcome.StaleReason?>()

    /** Every [staleBeforeCheck] question: the action, the snapshot it was planned on and the one judged. */
    val staleQuestions = mutableListOf<Triple<UiAction, SnapshotId?, SnapshotId?>>()

    /** Queues [outcome] for the next action or launch. */
    fun answers(outcome: ActionOutcome): ScriptedScreen = apply { outcomes.addLast(outcome) }

    override suspend fun staleBeforeCheck(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
    ): ActionOutcome.StaleReason? {
        staleQuestions += Triple(action, on, judged)
        unavailable?.let { throw ScreenUnavailableException(it) }
        return staleAnswers.removeFirstOrNull()
    }

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot {
        snapshotOptions += options
        unavailable?.let { throw ScreenUnavailableException(it) }
        return next().copy(detail = options.detail).also { latest = it }
    }

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome {
        actions += action to on
        this.judged += judged
        val queued = outcomes.firstOrNull()
        if (queued == null || queued.status == ActionOutcome.Status.Ok) {
            val read = reads.removeFirstOrNull() ?: latest ?: snapshots.first()
            checked += read
            val found = match
            val proceeds = if (found == null) check.proceed(read) else check.proceed(read, found)
            if (!proceeds) {
                return ActionOutcome(
                    ActionOutcome.Status.StaleRef(ActionOutcome.StaleReason.REJUDGED),
                    ActionOutcome.Effect.UNKNOWN,
                    read,
                ).also { latest = read }
            }
        }
        return (outcomes.removeFirstOrNull() ?: performed()).also { done -> done.after?.let { latest = it } }
    }

    override suspend fun launch(target: LaunchTarget): ActionOutcome {
        launches += target
        return (outcomes.removeFirstOrNull() ?: performed()).also { done -> done.after?.let { latest = it } }
    }

    override suspend fun frame(
        maxEdge: Int,
        som: Boolean,
    ): Frame? {
        frameRequests += maxEdge to som
        return frame
    }

    override suspend fun awaitChange(timeoutMs: Long): Boolean = changes

    private fun performed(): ActionOutcome =
        ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.CHANGED, next())

    private fun next(): ScreenSnapshot {
        check(snapshots.isNotEmpty()) { "ScriptedScreen has no snapshot" }
        return if (snapshots.size > 1) snapshots.removeFirst() else snapshots.first()
    }

    /** The surface a scripted screen is on by default, and snapshots to script it with. */
    companion object {
        /** The surface of a [ScriptedScreen] given none. */
        val SURFACE = SurfaceRef(7, SurfaceKind.AGENT)

        /** A minimal snapshot [id] of [pkg]. */
        fun snapshotOf(
            id: String,
            pkg: String? = "com.example.chat",
            elements: List<UiElement> = emptyList(),
            ocr: List<OcrLine>? = null,
            flags: Set<ScreenFlag> = emptySet(),
        ): ScreenSnapshot =
            ScreenSnapshot(
                id = SnapshotId(id),
                surface = SURFACE,
                pkg = pkg,
                activity = ".Main",
                elements = elements,
                ocr = ocr,
                quality = TreeQuality.GOOD,
                flags = flags,
                fingerprint = "fp-$id",
            )
    }
}
