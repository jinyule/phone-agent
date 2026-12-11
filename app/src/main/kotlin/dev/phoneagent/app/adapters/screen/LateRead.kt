package dev.phoneagent.app.adapters.screen

import android.util.Log
import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.TimeMark

/**
 * The parts of an action's read back that [lateRead] takes turns with: [read] reads the display
 * back in the action; [awaitWindow] waits for a window to come up or change and for the display
 * to settle again, calling its argument once that window event came, and says whether one came;
 * [capture] and [register] are the two halves of the second read ([ScreenObserver.capture],
 * [ScreenObserver.register]).
 */
internal class LateSteps(
    val read: suspend () -> ScreenSnapshot,
    val awaitWindow: suspend (onWindow: () -> Unit) -> Boolean,
    val capture: suspend () -> Capture,
    val register: (Capture) -> ScreenSnapshot,
) {
    internal companion object {
        /**
         * The steps of an action on [host] by [parts] that is read back at [detail], the display
         * at [geometry] as the action found it, its events from [watch].
         */
        fun of(
            parts: PortParts,
            host: ScreenHost,
            geometry: DisplayGeometry,
            detail: SnapshotDetail,
            watch: ChangeWatch,
        ): LateSteps =
            LateSteps(
                read = { parts.observer.observe(host, parts.samples.stamped(geometry), detail) },
                awaitWindow = { onWindow ->
                    watch.awaitChange(parts.timings.lateWindowMs) { event ->
                        isWindowChange(event).also { if (it) onWindow() }
                    }
                },
                capture = { parts.observer.capture(host, parts.samples.stamped(geometry)) },
                register = { parts.observer.register(it, detail).snapshot },
            )
    }
}

/**
 * Reads the display back after a tap or ENTER ([LateSteps.read]). When that read shows no change
 * since [baseline], the late phase follows: it waits for a window to come up or change and for the
 * display to settle again ([LateSteps.awaitWindow]), then reads it again, all by [deadline]. The
 * blocking calls of both reads are made in [reads] ([IsolatedReads.read]): the action stops
 * waiting for the second at [deadline], and for either when it is stopped from outside. The
 * second read is registered ([LateSteps.register]) only once it is back by then (checked again on
 * [deadline] itself, whether or not the wait's timeout fired first), and then always returned, so
 * a read given up changes no snapshot, ref or secure mark.
 *
 * Returns that second read, or the first when it showed a change, when no window came, when
 * [reads] is closed (there is then no wait: no read is made off the action any more), when what
 * was left until [deadline] after the first read is shorter than that read took (no wait either),
 * or when [deadline] passed first (the wait, the settle or the read is given up, the wait for a
 * read given up before to end included). The first read comes
 * with [OutcomeNote.LATE_READ_UNFINISHED] when a window did come up or change but the display was
 * not settled and read again by [deadline]. Only the deadline's own timeout is caught: a
 * cancellation from outside ends the action, and the second read with it. Logs which read the late
 * phase returned and why, with ids only.
 */
internal suspend fun lateRead(
    baseline: Baseline,
    deadline: TimeMark,
    reads: IsolatedReads,
    steps: LateSteps,
): ReadAfter {
    val readFrom = deadline.elapsedNow()
    val first = steps.read()
    val firstTook = deadline.elapsedNow() - readFrom
    if (baseline.effectOf(first) != ActionOutcome.Effect.NO_CHANGE) return ReadAfter(first)
    val left = -deadline.elapsedNow()
    val closed = reads.closed
    val skipped = closed || left < firstTook
    var windowCame = false
    val second = if (skipped) null else secondRead(left, deadline, reads, steps) { windowCame = true }
    val said =
        when {
            closed -> {
                "late wait skipped: the port is closed; ${first.id} returned"
            }

            skipped -> {
                "late wait skipped: ${left.inWholeMilliseconds} ms left, the read back took " +
                    "${firstTook.inWholeMilliseconds} ms; ${first.id} returned"
            }

            second != null -> {
                "late wait: a window changed; the second read ${second.id} returned"
            }

            windowCame -> {
                "late wait: a window changed, then the deadline passed before the second read; ${first.id} returned"
            }

            deadline.hasPassedNow() -> {
                "late wait: the deadline passed first; ${first.id} returned"
            }

            else -> {
                "late wait: no window changed; ${first.id} returned"
            }
        }
    Log.i(AndroidScreen.TAG, said)
    return when {
        second != null -> ReadAfter(second)
        windowCame -> ReadAfter(first, setOf(OutcomeNote.LATE_READ_UNFINISHED))
        else -> ReadAfter(first)
    }
}

/**
 * The second read of [lateRead]: once a window came ([LateSteps.awaitWindow], which calls
 * [onWindow]) and the display settled, captured in [reads], all within [left], which is what was
 * left until [deadline]; `null` when no window came or [left] ran out first. The one point where a
 * second read is taken is the timeout giving its capture back while [deadline] has not passed:
 * that capture is then registered ([LateSteps.register]) outside the timeout, so a read registered
 * is always the one returned, and one not given back by the timeout changes nothing. A capture the
 * timeout gives back once [deadline] has passed, as the timeout's own timer had not had its turn
 * yet, is dropped all the same: what it holds is the read alone, with nothing to free. One
 * exception, as for every read of the port: a stop from outside that comes while the read is
 * registered does not stop the registering, which is done whole, and the action then ends
 * cancelled, without that read. The model never sees that screen, and its id is skipped;
 * the port's refs count it all the same, so the next screen's refs carry over from its tree, and
 * screens after it give and show refs as usual. A diff against it is never shown: the agent's
 * record of the screens (`dev.phoneagent.core.agent.RecordingScreen`) drops a diff whose base is
 * not the latest screen the model saw. So an action that names no screen, and a read of the
 * screen, give the model the next screen whole; an action on the latest screen the model saw
 * gives the diff against that screen, as usual. Registering
 * makes no blocking call and does not suspend; it is work for the processor alone, with no bound
 * of its own on how long it takes (that is up to the scheduling and the size of the read), and it
 * may end the action that long after [left]. The deadline is checked to leave 5 s of the tool's
 * budget ([ScreenTimings.lateDeadlineMs]) for that and for the outcome.
 */
private suspend fun secondRead(
    left: Duration,
    deadline: TimeMark,
    reads: IsolatedReads,
    steps: LateSteps,
    onWindow: () -> Unit,
): ScreenSnapshot? =
    withTimeoutOrNull(left) {
        if (steps.awaitWindow(onWindow)) reads.read(steps.capture) else null
    }?.takeUnless { deadline.hasPassedNow() }?.let(steps.register)

/** The screen an action reports as after it, with what its outcome notes about that read. */
internal class ReadAfter(
    val snapshot: ScreenSnapshot,
    val notes: Set<OutcomeNote> = emptySet(),
)

/** A window came up, went away or changed what it shows as a whole (an activity, a dialog). */
private fun isWindowChange(event: A11yEvent): Boolean =
    event.type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || event.type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
