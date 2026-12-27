package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.tools.ToolsConfig

/** What a tap or key's budget keeps after its late phase, for the outcome to be presented and recorded. */
private const val ACTION_RESULT_MARGIN_MS = 5_000L

/**
 * Tunable waits, gesture durations and read limits of [AndroidScreen], validated on construction.
 *
 * @property quietMs event silence that counts as settled (phase1 §3.3: 300 ms).
 * @property settleCapMs longest wait for the display to settle after an action (phase1 §3.3: 3 s).
 * @property launchWaitMs longest wait for a launched app to reach the front.
 * @property lateWindowMs after a tap or ENTER whose display settled without any change, how much
 *   longer a window may take to come up or change (a page another app starts, drawn after the
 *   click's own events have gone quiet) before the action is reported as changing nothing; 0 does
 *   not wait. It bounds only this wait for a window event: once one came, the display settles
 *   again (at most [settleCapMs]) and is read once more, all within [lateDeadlineMs]. At most
 *   [launchWaitMs]: a page a tap may have started is not waited for longer than an app that was
 *   launched.
 * @property lateDeadlineMs by when, counted from the start of the action, the wait of
 *   [lateWindowMs], its second settle and its extra read end: an extra read still running then is
 *   given up and the action reports its first read back, with that read's marks (such as
 *   SECURE); when less is left than the first read back took, there is no such wait. The extra
 *   read's blocking accessibility calls are made off the action, so one that blocks does not hold
 *   the action past this either; a capture given back after this is dropped, whether or not the
 *   wait's own timeout fired first, and the read given up changes no snapshot, ref or mark. An
 *   extra read back by then is registered and returned (unless the action is stopped from
 *   outside while it is registered: it is registered whole and the action ends cancelled, as
 *   with every read of the port). Registering makes no
 *   blocking call and does not suspend, but has no bound of its own on how long it takes: it
 *   uses the 5 s left below, with the presenting of the outcome. It bounds only this late phase:
 *   the first read back and the read before the action have no deadline of their own, but are
 *   made off the action as well, so the tool's budget or a stop ends the action while one of
 *   their calls blocks. At most
 *   the tools' default action budget ([ToolsConfig.actionTimeoutMs], 20 s) less 5 s, which are
 *   left for the outcome to be presented and recorded: one read back of a secure window may take
 *   [screenshotWaitMs] (10 s), and with the default no tap or ENTER whose reads are that slow
 *   turns into a tool timeout.
 * @property readbackCapMs longest wait for a text field to report what was typed before the next
 *   input fallback is tried.
 * @property pasteWaitMs longest wait for a pasted field to change before the clipboard is restored.
 * @property tapMs how long a tap gesture holds.
 * @property longPressMs how long a long-press gesture holds, at least; longer where the display takes
 *   longer to long-press ([holdOf]).
 * @property longPressMarginMs how much longer than the display's long-press time a long press is
 *   held: a view busy when the touch goes down starts counting late.
 * @property longPressCapMs longest a long press is held, from [longPressMs] to
 *   [MAX_LONG_PRESS_CAP_MS]; one that needs longer is not made.
 * @property scrollSwipeMs duration of the swipe that replaces a refused scroll action.
 * @property gestureSlackMs extra time after a gesture's duration before an unanswered dispatch counts as not
 *   answered in time: it may have happened, and it is not made again.
 * @property clickUncertainMs a node click answered `false` after at least this long is taken as the
 *   platform's timeout: the press is reported as one that may have run, not as one the app
 *   refused (neither is repeated with a gesture); below the platform's 5 s interaction timeout.
 * @property screenshotWaitMs longest wait for a screenshot (the system's retry interval included);
 *   then the frame is reported as unavailable.
 * @property snapshotsKept how many recent snapshots act(on = …) can still resolve refs against; an
 *   action made registers two (the read it is judged again on, then the one after it).
 * @property noWindowWaitMs how long a read of the agent display that finds no window is made again
 *   before the screen is given as one without a window (`ScreenFlag.NO_WINDOW`): an app
 *   coming up, or a window list that lags a task's move; the reads' own time counts. At most
 *   [MAX_NO_WINDOW_WAIT_MS], so an action still ends within its tool's timeout, and at most
 *   [readDeadlineMs] less [NO_WINDOW_READ_MARGIN_MS].
 * @property noWindowPollMs time between two of those reads; shorter than [noWindowWaitMs].
 * @property readDeadlineMs the shortest time a caller gives one snapshot of the display: the
 *   runtime's own look after an approval or a handoff (`LoopConfig.recheckScreenTimeoutMs`, whose
 *   default this is; a task with another one passes it here). A snapshot still reading the display
 *   again then is cancelled, and the runtime gets no screen then, also while a blocking call of
 *   the read has not returned (the read is made off the call, [IsolatedReads]).
 * @property nodeBudget most node queries one read of the display makes ([NodeBudget]): each node
 *   the walk visits, and each child queried to name a clickable container without a label of its
 *   own. Once they are spent the rest of the tree is cut, a window left with nodes unvisited
 *   counts as not walked ([TouchWindow.tree]), and a container they ran out in while naming it
 *   has no name. At least 1.
 */
internal data class ScreenTimings(
    val quietMs: Long = 300,
    val settleCapMs: Long = 3_000,
    val launchWaitMs: Long = 5_000,
    val lateWindowMs: Long = 2_000,
    val lateDeadlineMs: Long = 12_000,
    val readbackCapMs: Long = 1_000,
    val pasteWaitMs: Long = 1_500,
    val tapMs: Long = 60,
    val longPressMs: Long = 800,
    val longPressMarginMs: Long = 300,
    val longPressCapMs: Long = 5_000,
    val scrollSwipeMs: Long = 350,
    val gestureSlackMs: Long = 2_000,
    val clickUncertainMs: Long = 4_000,
    val screenshotWaitMs: Long = 10_000,
    val snapshotsKept: Int = 12,
    val noWindowWaitMs: Long = 2_000,
    val noWindowPollMs: Long = 50,
    val readDeadlineMs: Long = LoopConfig.DEFAULT_RECHECK_SCREEN_TIMEOUT_MS,
    val nodeBudget: Int = DEFAULT_NODE_BUDGET,
) {
    init {
        val positive =
            mapOf(
                "quietMs" to quietMs,
                "settleCapMs" to settleCapMs,
                "launchWaitMs" to launchWaitMs,
                "readbackCapMs" to readbackCapMs,
                "pasteWaitMs" to pasteWaitMs,
                "tapMs" to tapMs,
                "longPressMs" to longPressMs,
                "longPressMarginMs" to longPressMarginMs,
                "scrollSwipeMs" to scrollSwipeMs,
                "gestureSlackMs" to gestureSlackMs,
                "clickUncertainMs" to clickUncertainMs,
                "screenshotWaitMs" to screenshotWaitMs,
                "noWindowWaitMs" to noWindowWaitMs,
                "noWindowPollMs" to noWindowPollMs,
                "readDeadlineMs" to readDeadlineMs,
            ).filterValues { it <= 0 }
        require(positive.isEmpty()) { "ScreenTimings must be positive: $positive" }
        require(quietMs < settleCapMs) { "quietMs ($quietMs) must be shorter than settleCapMs ($settleCapMs)" }
        require(tapMs < longPressMs) { "tapMs ($tapMs) must be shorter than longPressMs ($longPressMs)" }
        require(longPressCapMs in longPressMs..MAX_LONG_PRESS_CAP_MS) {
            "longPressCapMs must be in longPressMs ($longPressMs)..$MAX_LONG_PRESS_CAP_MS, got $longPressCapMs"
        }
        require(quietMs < clickUncertainMs) {
            "quietMs ($quietMs) must be shorter than clickUncertainMs ($clickUncertainMs)"
        }
        require(lateWindowMs in 0..launchWaitMs) {
            "lateWindowMs must be in 0..launchWaitMs ($launchWaitMs), got $lateWindowMs"
        }
        val latestDeadline = ToolsConfig().actionTimeoutMs - ACTION_RESULT_MARGIN_MS
        require(lateDeadlineMs in 1..latestDeadline) {
            "lateDeadlineMs must be in 1..$latestDeadline (the tools' default action budget less " +
                "$ACTION_RESULT_MARGIN_MS ms), got $lateDeadlineMs"
        }
        require(snapshotsKept >= 1) { "snapshotsKept must be >= 1, got $snapshotsKept" }
        require(nodeBudget >= 1) { "nodeBudget must be >= 1, got $nodeBudget" }
        require(noWindowPollMs < noWindowWaitMs) {
            "noWindowPollMs ($noWindowPollMs) must be shorter than noWindowWaitMs ($noWindowWaitMs)"
        }
        require(noWindowWaitMs <= MAX_NO_WINDOW_WAIT_MS) {
            "noWindowWaitMs must be at most $MAX_NO_WINDOW_WAIT_MS, got $noWindowWaitMs"
        }
        require(noWindowWaitMs + NO_WINDOW_READ_MARGIN_MS <= readDeadlineMs) {
            "noWindowWaitMs ($noWindowWaitMs) must leave $NO_WINDOW_READ_MARGIN_MS ms of readDeadlineMs " +
                "($readDeadlineMs) for the reads"
        }
    }

    /**
     * How long a long press is held on a display that takes touches as [touch] says (`null` when it
     * does not say): [longPressMs], or [longPressMarginMs] past the display's own long-press time
     * if the sum is longer. Returns `null` if the required hold including the margin exceeds
     * [longPressCapMs]. A shorter hold could be taken for a tap.
     */
    fun holdOf(touch: TouchSurface?): Long? {
        val needed = if (touch == null) 0L else touch.longPressTimeoutMs + longPressMarginMs
        return maxOf(longPressMs, needed).takeIf { it <= longPressCapMs }
    }
}

/**
 * Upper bound of [ScreenTimings.longPressCapMs]: the longest stroke the helper injects, and within
 * the tools' 20 s action timeout.
 */
internal const val MAX_LONG_PRESS_CAP_MS: Long = 10_000

/** Default of [ScreenTimings.nodeBudget]. */
internal const val DEFAULT_NODE_BUDGET: Int = 4000

/** Upper bound of [ScreenTimings.noWindowWaitMs]; well within the tools' 20 s action timeout. */
internal const val MAX_NO_WINDOW_WAIT_MS: Long = 5_000

/**
 * What [ScreenTimings.readDeadlineMs] keeps beyond [ScreenTimings.noWindowWaitMs]: the read that
 * starts as the wait ends and reads a whole tree, and the spill check the agent display makes
 * before a snapshot (`SpillWatch`).
 */
internal const val NO_WINDOW_READ_MARGIN_MS: Long = 1_500
