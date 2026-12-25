/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit d756686,
 * app/src/main/java/com/wangzan101/mika/cap/phone/a11y/AndroidScreen.kt).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: the watch of the main display around an action
 * (armSpillWatch, takeSpill, pullBack) rewritten in English as a decorator of the agent display's
 * ScreenPort; a watch's arrivals are judged as a whole and only those not judged before are acted
 * on; the late check (lateSpill) only while the last watch's window is open, and after the next
 * watch opened; what is moved back is muted; the user taking the agent's app is only unmuted, for
 * what was muted for its task too.
 */
package dev.phoneagent.app.adapters.surface

import android.util.Log
import dev.phoneagent.app.adapters.screen.ChangeWatch
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.ScreenSystem
import dev.phoneagent.app.adapters.screen.ScreenTimings
import dev.phoneagent.app.adapters.screen.SpillJudge
import dev.phoneagent.app.adapters.screen.UserTaps
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Decorates the [port] of [held]'s display to move spills off the main display. It wraps [act],
 * [launch] and [snapshot] and delegates the other calls to [port]. This is a port decorator,
 * not one of the loop's interception points. See `docs/design/phase1-architecture.md` §3.8.
 *
 * Around each action: its start (`since`, [ScreenSystem.uptimeMs]) and the task then on top of the
 * main display (the helper's `watchMainScreen`, which keeps watching for
 * [SurfaceConfig.spillWindowMs]); the user's taps on the main display are recorded up to
 * `since + window` ([ScreenHost.userTaps]). After the action, the helper's arrivals since `since`
 * are judged together ([SpillJudge]; this app and the home apps are never spills):
 * - a [SpillJudge.Verdict.PullBack] is moved back to the agent display. The apps of the pages
 *   its task showed since `since` and the app it was started with are muted. They may differ if
 *   another app's page (such as a permission dialog) came up. An app whose pages the task closed
 *   again ([closedPages]) is not, unless it was muted before or is still in use on the display
 *   ([HeldDisplay.muteMoved]). Known limitation: closed is told by the task being back at a page it
 *   showed before, and a page of the same name opened anew on top of another app's, or brought to
 *   the front of the task, looks the same; the other app's page, still under it, is then not
 *   muted and is heard if it comes up again. Just before each move, the watch
 *   reads the user's taps and the launches this app made for the user again. A task the user
 *   tapped since it came up, or one this app started for them, stays in place without a new mute
 *   and is reported as a [SpillJudge.Verdict.InUse] is.
 *   The last one moved is waited for on top ([SurfaceConfig.takeBackWaitMs]), the display
 *   for its events to settle, and the screen is read again, at the detail of the action's `after`,
 *   as the outcome's `after`, without a diff: another app is on it now. Effect
 *   [ActionOutcome.Effect.SPILLED_BACK].
 * - a [SpillJudge.Verdict.InUse] is left with the user. Effect
 *   [ActionOutcome.Effect.OPENED_FOR_USER] takes precedence over a move. The model must not repeat
 *   what opened a page in the user's app.
 * - an arrival from the agent display itself means the user took the app. [HeldDisplay.taken]
 *   unmutes and forgets its packages and those muted when its task was moved back. The task is
 *   left in place and the effect stays.
 *
 * The status stays the action's. Apps on the policy's lists are moved back too. The runtime
 * withholds their screens when it judges the resulting screen. An app this app started for the user
 * ([UserTaps.ownLaunch], as for a settings page) is no spill: its first arrival within
 * [SurfaceConfig.ownLaunchValidMs] of the start, and the next pages of that task while it stays on
 * top, whether or not a watch was open as it started.
 *
 * Late arrivals: An action first opens its own watch. While the previous action's window is
 * open, arrivals for that window are judged again with the taps recorded since. A [snapshot]
 * checks the previous window too and opens no watch. Each arrival is judged once, by the watch whose
 * window it is in ([SpillLedger]): what comes up as the action starts is in one of the two. A
 * spill found then is moved back as above; the action is not done and gives
 * [ActionOutcome.Status.Failed] with effect SPILLED_BACK and the screen read again: it was planned
 * on a screen another app has replaced. The watch opened for it is dropped and the next look is
 * again the last action's, whose top task before it is what shows again once the spill is gone;
 * the taps stay recorded to the dropped watch's end. A snapshot is simply of the screen after the
 * move.
 *
 * Handoffs: Handing an app to the user ends the last watch ([SpillLedger.clear]). No watch
 * opens while the app is with the user ([HeldDisplay.handed]). Apps opened on the main display during
 * or at the end of that handoff do not count as spills.
 *
 * A helper call that is not answered ([HelperCallException]) is logged and leaves the outcome as
 * the step before it left it: nothing more of the main display is known then. Logs name tasks, not
 * packages.
 */
internal class SpillWatch(
    /** The port of [held]'s display it watches over. */
    val port: ScreenPort,
    held: HeldDisplay,
    connection: () -> ScreenHost?,
    system: ScreenSystem,
    options: Options = Options(),
) : ScreenPort by port,
    AutoCloseable {
    /**
     * Construction options.
     *
     * @property config the window, the wait for a task moved back and the time between two looks.
     * @property timings how long the display may take to settle after a move (the port's own).
     * @property io dispatcher for the helper's blocking calls and the package manager.
     */
    class Options(
        val config: SurfaceConfig = SurfaceConfig(),
        val timings: ScreenTimings = ScreenTimings(),
        val io: CoroutineDispatcher = Dispatchers.IO,
    )

    private val main = MainDisplayWatch(held, connection, system, options)

    /** Detail of the latest screen this port gave: a screen read again after a move is read at it. */
    @Volatile
    private var latest = SnapshotDetail.BRIEF

    override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot {
        main.lateMoved(main.last())
        return port.snapshot(options).also { latest = it.detail }
    }

    override suspend fun act(
        action: UiAction,
        on: SnapshotId?,
        judged: SnapshotId?,
        check: ActionCheck,
    ): ActionOutcome = watched { port.act(action, on, judged, check) }

    override suspend fun launch(target: LaunchTarget): ActionOutcome = watched { port.launch(target) }

    /** Closes [port] when it is [AutoCloseable]. */
    override fun close() {
        (port as? AutoCloseable)?.close()
    }

    private suspend fun watched(action: suspend () -> ActionOutcome): ActionOutcome {
        val last = main.last()
        val watch = main.open()
        if (main.lateMoved(last)) return lateSpill()
        watch?.let(main::watching)
        val outcome = action()
        outcome.after?.let { latest = it.detail }
        return if (watch == null) outcome else settled(watch, outcome)
    }

    private suspend fun settled(
        watch: SpillJudge.Watch,
        outcome: ActionOutcome,
    ): ActionOutcome {
        val judged = main.judged(watch)
        val back = main.movedBack(judged)
        val moved = back.last != null
        val inUse = back.inUse || judged.verdicts.any { it is SpillJudge.Verdict.InUse }
        val effect =
            when {
                inUse -> ActionOutcome.Effect.OPENED_FOR_USER
                moved -> ActionOutcome.Effect.SPILLED_BACK
                else -> outcome.effect
            }
        return if (moved) {
            val after = port.snapshot(SnapshotOptions(outcome.after?.detail ?: latest))
            latest = after.detail
            // The screen is read anew: a note on the action's own read back no longer holds.
            outcome.copy(
                effect = effect,
                after = after,
                diff = null,
                notes =
                    outcome.notes - OutcomeNote.LATE_READ_UNFINISHED,
            )
        } else {
            outcome.copy(effect = effect)
        }
    }

    /** The outcome of an action not done for a late spill moved back: the screen is read again. */
    private suspend fun lateSpill(): ActionOutcome {
        val after = port.snapshot(SnapshotOptions(latest))
        return ActionOutcome(ActionOutcome.Status.Failed(LATE_SPILL), ActionOutcome.Effect.SPILLED_BACK, after)
    }
}

/**
 * The main display as [SpillWatch] watches it for [held]'s display: the watch of one action
 * ([open]), the verdicts on what came up during it ([judged]), the move back ([movedBack]), the
 * late check ([lateMoved]). A helper call that is not answered is logged and answers as if nothing
 * more were known.
 */
private class MainDisplayWatch(
    private val held: HeldDisplay,
    private val connection: () -> ScreenHost?,
    private val system: ScreenSystem,
    private val options: SpillWatch.Options,
) {
    private val windowMs = options.config.spillWindowMs
    private val launchValidMs = options.config.ownLaunchValidMs

    /** The home apps; read on the io dispatcher when first needed. */
    @Volatile
    private var homes: Set<String>? = null

    /** The last action's watch while its window is open; `null` after it, or before any action. */
    fun last(): SpillJudge.Watch? = held.spills.open(system.uptimeMs())

    /**
     * Starts the watch of one action, the user's taps recorded up to its end; `null` while an app is
     * with the user, or without an answer. It is the last action's once [watching].
     */
    suspend fun open(): SpillJudge.Watch? {
        if (held.handed != null) return null
        val since = system.uptimeMs()
        connection()?.userTaps?.recordUntil(since + windowMs)
        val top =
            withContext(options.io) { asked("watchMainScreen") { held.helper.watchMainScreen(windowMs.toInt()) } }
        return top?.let { SpillJudge.Watch(since, windowMs, it) }
    }

    /** [watch] is the last action's from now on: the one looked at late. */
    fun watching(watch: SpillJudge.Watch) {
        held.spills.watching(watch)
    }

    /**
     * The verdicts on the arrivals of [watch] not judged before, judged with all of them; the user
     * taking the agent's app among them is unmuted here. One after [watch]'s window is left to the
     * watch it is in. Cut short once the ledger took them (a cancellation, a read that throws),
     * those not judged before are not judged: the next look in their window judges them again
     * ([SpillLedger.untried]), and the cancellation or the exception goes on. The caller's coroutine
     * is checked once the local reads return, before any arrival is matched with a start of this
     * app, and again before the verdicts are given. A check that sees it cancelled stops there; a
     * start matched with an arrival before that stays matched ([UserTaps.launchedForUser]): only
     * the arrivals are given back, and the start vouches for its arrival when it is judged again.
     */
    suspend fun judged(watch: SpillJudge.Watch): Judged {
        val arrivals =
            withContext(options.io) { asked("mainArrivals") { held.helper.mainArrivals(watch.since).arrivals } }
                ?: return Judged(emptyList(), emptyMap())
        val homes = withContext(options.io) { homes() }
        val fresh = held.spills.notJudged(arrivals, watch)
        return held.spills.untriedIfCut({ fresh }) {
            withContext(options.io) { unmuteTaken(fresh) }
            val userTaps = connection()?.userTaps
            val taps = userTaps?.recent().orEmpty()
            currentCoroutineContext().ensureActive()
            val launched = { arrival: MainArrival -> launchedForUser(userTaps, arrival) }
            val verdicts =
                SpillJudge
                    .decide(arrivals, watch, system.ownPackage, homes, SpillJudge.Hand(taps, launched))
                    .filter { it.arrival in fresh }
            currentCoroutineContext().ensureActive()
            Judged(verdicts, shownPerTask(arrivals, homes + system.ownPackage))
        }
    }

    /** Moves back what spilled within [last], the last action's watch, and was not judged before; whether any moved. */
    suspend fun lateMoved(last: SpillJudge.Watch?): Boolean {
        if (last == null) return false
        return movedBack(judged(last)).last != null
    }

    /**
     * Moves [judged]'s spills back ([moved]), then waits for the last one moved on top and the
     * display to settle. Cut short (a cancellation, a read that throws), also before the first
     * move, the spills not tried are judged again by the next look in their window
     * ([SpillLedger.untried]), and the cancellation or the exception goes on.
     */
    suspend fun movedBack(judged: Judged): Moves {
        val spills = judged.verdicts.filterIsInstance<SpillJudge.Verdict.PullBack>()
        if (spills.isEmpty()) return Moves(last = null, inUse = false)
        val tried = AtomicInteger()
        return held.spills.untriedIfCut({ spills.drop(tried.get()).map { it.arrival } }) {
            val events = connection()?.events ?: emptyFlow()
            ChangeWatch.watching(events, held.displayId, options.timings) { watch ->
                val moves = withContext(options.io) { moved(spills, judged.shown, tried) }
                moves.last?.let { last ->
                    onTop(last)
                    watch.awaitSettled(options.timings.settleCapMs)
                }
                moves
            }
        }
    }

    private fun homes(): Set<String> = homes ?: system.homePackages().also { homes = it }

    /** Whether this app started [arrival] for the user, as [userTaps] tell for this display's helper. */
    private fun launchedForUser(
        userTaps: UserTaps?,
        arrival: MainArrival,
    ): Boolean = userTaps?.launchedForUser(arrival, held.helper, launchValidMs) == true

    /**
     * The user took an app of the agent display onto the main one: its sound comes back, for what
     * was muted when its task was moved back and what is on it now, but for what a task still on
     * the agent display uses, or all of it when the helper cannot tell that ([HeldDisplay.taken]).
     */
    private fun unmuteTaken(arrivals: List<MainArrival>) {
        arrivals
            .filter { it.from == held.displayId }
            .forEach { held.taken(it.taskId, packagesOf(it)) }
    }

    /**
     * Moves each of [spills] to the agent display and mutes its packages, with those its task
     * showed ([shown], [Judged.shown]) and did not close again. Just before each move the user's
     * taps on the main display and this app's starts for the user are read again (only those, not
     * the helper's arrivals): one the user tapped at or after it came up, and one this app started
     * for them, is left with them, neither moved nor muted ([Moves.inUse]).
     *
     * The caller's coroutine is checked before each read, after it before the spill is matched
     * with a start of this app, and before the spill counts as tried, so before its move: once a
     * check sees it cancelled, or a read throws, no other spill is read nor moved, one moved before
     * is muted, and the cancellation or the exception goes on. A start matched with the spill before
     * the check saw the cancellation stays matched ([UserTaps.launchedForUser]): the next look
     * judges the spill again, and the start vouches for it. [tried] counts the spills tried, in
     * order: once cut short, those after them are not judged ([movedBack]).
     *
     * An accepted gap (phase1 §3.8): the read again asks for the spill at hand only. When this app's
     * start of an app with two spills here is seen only as the first one is tried, the read again
     * of the second one, which no longer looks at the first, matches the second one with it and
     * leaves it, though the start's first arrival is the first one: moved, or left on the main
     * display when the helper refuses the move. Moved, the first one's packages are muted, so the
     * second one, of the same app, may be silent too. Cut short during that move, the next look
     * matches the start with the first one again, oldest first, and moves the second one.
     */
    private suspend fun moved(
        spills: List<SpillJudge.Verdict.PullBack>,
        shown: Map<Int, Shown>,
        tried: AtomicInteger,
    ): Moves {
        var last: Int? = null
        var inUse = false
        for (spill in spills) {
            val arrival = spill.arrival
            val task = arrival.taskId
            currentCoroutineContext().ensureActive()
            val userTaps = connection()?.userTaps
            val tapped = SpillJudge.tappedSince(arrival, userTaps?.recent().orEmpty())
            currentCoroutineContext().ensureActive()
            val launched = !tapped && launchedForUser(userTaps, arrival)
            currentCoroutineContext().ensureActive()
            tried.incrementAndGet()
            when {
                tapped -> {
                    inUse = true
                    Log.i(
                        TAG,
                        "task $task spilled onto the main display and the user took it before it was moved back",
                    )
                }

                launched -> {
                    inUse = true
                    Log.i(TAG, "task $task was started by this app for the user; it is not moved back")
                }

                asked("moveTask") { held.helper.moveTask(task, held.displayId) } == true -> {
                    val pages = shown.getValue(task)
                    val packages = (packagesOf(arrival) + pages.packages).distinct()
                    held.muteMoved(task, packages, pages.closed, arrival.basePackage)
                    Log.i(TAG, "task $task spilled onto the main display and was moved back to ${held.displayId}")
                    last = task
                }

                else -> {
                    Log.w(TAG, "task $task spilled onto the main display and was not moved back")
                }
            }
        }
        return Moves(last, inUse)
    }

    private suspend fun onTop(task: Int) {
        val config = options.config
        val back =
            withTimeoutOrNull(config.takeBackWaitMs) {
                while (withContext(options.io) { asked("topTask") { held.helper.topTask(held.displayId) } } != task) {
                    delay(config.pollMs)
                }
            }
        if (back == null) Log.w(TAG, "task $task not on top of ${held.displayId} within ${config.takeBackWaitMs} ms")
    }
}

private const val TAG = "PhoneAgentSpills"

/**
 * What a move back did: the task moved last, `null` for none; whether one was left with the user
 * because they tapped it, or this app started it for them, before its move
 * ([SpillJudge.Verdict.InUse]'s effect).
 */
private class Moves(
    val last: Int?,
    val inUse: Boolean,
)

/**
 * What was judged of one watch: the [verdicts], and per Android task what it [shown] on the main
 * display since the watch began ([shownPerTask]).
 */
private class Judged(
    val verdicts: List<SpillJudge.Verdict>,
    val shown: Map<Int, Shown>,
)

/** The [packages] of the pages a task showed, in order, and those it [closed] again ([closedPages]). */
private class Shown(
    val packages: List<String>,
    val closed: Set<String>,
)

/**
 * Per task of [arrivals], the packages of its pages, in order, but for [excluded] ones (this app
 * and the home apps, never muted). A page under the last one goes to the agent display with its
 * task, and its window on the main display is looked at only once the watch ends
 * ([MainDisplaySounds]): not muted at the move, it would be heard from then on.
 */
private fun shownPerTask(
    arrivals: List<MainArrival>,
    excluded: Set<String>,
): Map<Int, Shown> =
    arrivals
        .groupBy { it.taskId }
        .mapValues { (_, pages) ->
            Shown(pages.mapNotNull { it.packageName }.distinct() - excluded, closedPages(pages))
        }

/**
 * The packages none of whose pages is left in a task that showed [pages], in order: a task back at
 * a page it still had, the same activity of the same package, closed those it opened since. Pages
 * without that evidence count as open, and all do when a page's name is not known.
 */
private fun closedPages(pages: List<MainArrival>): Set<String> {
    if (pages.any { it.packageName == null || it.activity == null }) return emptySet()
    val names = pages.map { it.packageName to it.activity }
    val open = ArrayList<Pair<String?, String?>>()
    for (name in names) {
        val at = open.indexOf(name)
        if (at < 0) open += name else open.subList(at + 1, open.size).clear()
    }
    return names.mapNotNull { it.first }.toSet() - open.mapNotNull { it.first }.toSet()
}

/** The apps of [arrival]: its top page's and the one its task was started with, each once. */
private fun packagesOf(arrival: MainArrival): List<String> =
    listOfNotNull(arrival.packageName, arrival.basePackage).distinct()

/** Why an action was not done after a late spill moved back (model-visible, agent-display golden). */
private const val LATE_SPILL =
    "an app opened on the user's screen after the last action and was moved here; nothing was done, observe first"

/**
 * [block]'s result. Cut short (a cancellation, an exception), the arrivals [untried] gives then are
 * not judged from now on ([SpillLedger.untried]): the next look in their window judges them again;
 * the cancellation or the exception goes on. Neither lambda can return from the caller
 * (`crossinline`): a block that did would give back the arrivals it judged.
 */
private suspend inline fun <T> SpillLedger.untriedIfCut(
    crossinline untried: () -> List<MainArrival>,
    crossinline block: suspend () -> T,
): T {
    var done = false
    try {
        return block().also { done = true }
    } finally {
        if (!done) untried(untried())
    }
}

/** [call], a helper call; `null`, logged, when the helper does not answer it. */
private inline fun <T> asked(
    what: String,
    call: () -> T,
): T? =
    try {
        call()
    } catch (unanswered: HelperCallException) {
        // Nothing more is known of the main display then; the outcome stands as it is.
        Log.w(TAG, "$what was not answered", unanswered)
        null
    }

/**
 * What [SpillWatch] keeps of the main display for one agent display ([HeldDisplay.spills]): the
 * last action's watch for late arrivals and the arrivals already judged so each is handled once.
 * Thread-safe.
 */
internal class SpillLedger {
    private var watch: SpillJudge.Watch? = null

    /**
     * The arrivals judged, by their number ([MainArrival.seq]), each with its time: two alike in
     * every other field (two pages of one task in one millisecond) are two. Not a time: another
     * arrival can come in the same millisecond. The numbers are those of the helper of the
     * [HeldDisplay] this ledger is part of, which goes with that helper: a new helper numbers from
     * 0 again, on a new display with a new ledger.
     */
    private val judged = HashMap<Long, Long>()

    /** The last action's watch while its window is open at [now]; `null` after it, or before any action. */
    fun open(now: Long): SpillJudge.Watch? = synchronized(this) { watch?.takeIf { now <= it.since + it.windowMs } }

    /**
     * [watch] is the last action's from now on, once the late check of the one before it is done.
     * The arrivals judged before its start are forgotten: none is asked for again.
     */
    fun watching(watch: SpillJudge.Watch) {
        synchronized(this) {
            this.watch = watch
            judged.values.removeAll { at -> at < watch.since }
        }
    }

    /**
     * The ones of [arrivals] not judged before, in their order. Those in [watch]'s window are judged
     * from now on; one after it is left to the watch whose window it is in.
     */
    fun notJudged(
        arrivals: List<MainArrival>,
        watch: SpillJudge.Watch,
    ): List<MainArrival> =
        synchronized(this) {
            arrivals.filter { arrival ->
                if (watch.covers(arrival.at)) judged.put(arrival.seq, arrival.at) == null else arrival.seq !in judged
            }
        }

    /**
     * [arrivals], judged in their window but not acted on (the verdicts, or a move back, cut short
     * before them), are not judged from now on: the next look in their window judges them again.
     */
    fun untried(arrivals: List<MainArrival>) {
        synchronized(this) { arrivals.forEach { judged.remove(it.seq) } }
    }

    /** When the last action's window ends, if [at] is within it; `null` otherwise, or before any action. */
    fun endOfWindow(at: Long): Long? =
        synchronized(this) { watch?.takeIf { it.covers(at) }?.let { it.since + it.windowMs } }

    /** Ends the last action's watch when an app goes to the user. */
    fun clear() {
        synchronized(this) { watch = null }
    }
}
