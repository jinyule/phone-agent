/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit d756686,
 * app/src/main/java/com/wangzan101/mika/cap/phone/a11y/MainScreenSpill.kt).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: rewritten in English; only isUserTap, decide and its verdict
 * are taken (the system chooser, the picked app and the sign-in pages are not, WP14 D5); arrivals
 * are the helper's MainArrival, and an action's start, window and top task are one Watch; a task
 * started with this app is not a spill, nor the user's app in use; a spill the user opens again
 * before it is moved back is theirs (Mika's decide kept the verdict on it).
 */
package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.helper.MainArrival
import dev.phoneagent.privileged.ArrivalKeys

/**
 * Whether an action on the agent display opened an app on the user's main display (WP14 design
 * §4.2). An app that opens another one from the background (a service, a notification's
 * trampoline, a system chooser, a hand-over to another user) lands on the main display, where the
 * system puts such starts: the agent display shows no change, and the model would try again and
 * again. What is told apart here as opened by the action is moved back to the agent display.
 *
 * Only the tasks that came up on top of the main display within an action's [Watch] are judged
 * spills; this app's starts are matched with all the arrivals read ([Hand.launched]), also those
 * outside the watch. Not a spill:
 * - one outside `[since, since + windowMs]`;
 * - one without a package, or not an ordinary app page (a launcher, recents);
 * - one of this app or a home app, and one whose task was started with this app (its page opening
 *   another app's page, without a new task);
 * - one that came from another display ([MainArrival.from] neither [NEW] nor [MAIN]): moved from
 *   an agent display, by a handoff or by the user from recents;
 * - one no longer on the main display;
 * - one that came after the user went to a home app, or tapped the main display, within the
 *   watch: the user opened it, and a spill of its task before it is theirs too;
 * - one this app started for the user ([Hand.launched], [UserTaps.launchedForUser]), and of its
 *   task a spill before it and the next pages while the task stays on top; not the task on top
 *   again after another app, not another task, also not of the same app, nor the other apps that
 *   came up after it;
 * - the task that was on top before the action, on top again without a new page (it shows again
 *   when the one above it goes).
 *
 * [Verdict.InUse], left where it is: one the user taps already, after it came up; and a new page
 * of the task that was on top before the action (the app the user is using was opened, in front
 * of the user). Everything else is a [Verdict.PullBack]. Not pure: asking [Hand.launched] matches
 * a start of this app with its arrival ([UserTaps.launchedForUser]).
 */
internal object SpillJudge {
    /** The main display's id. */
    const val MAIN: Int = 0

    /** [MainArrival.from] of a task not seen on any display before. */
    const val NEW: Int = ArrivalKeys.FROM_NEW

    /**
     * A tap of the user on the main display at [at] (`SystemClock.uptimeMillis`), in [packageName]
     * (`null` when unknown).
     */
    data class Tap(
        val at: Long,
        val packageName: String?,
    )

    /**
     * One action's watch: it started at [since] and counts [windowMs] long; [topBefore] was then on
     * top of the main display.
     */
    data class Watch(
        val since: Long,
        val windowMs: Long,
        val topBefore: Int,
    ) {
        /** Whether [at] is within the watch, `[since, since + windowMs]`. */
        fun covers(at: Long): Boolean = at in since..since + windowMs
    }

    /**
     * What shows the user's own hand on the main display: their [taps], and [launched], whether
     * this app started an arrival for them ([UserTaps.launchedForUser]). [decide] asks [launched]
     * once for each arrival it is given, oldest first, also for one outside the watch or that is no
     * spill (gone by the read, not an ordinary page, from another display, in a task started with
     * this app: a page of another app it opened without a new task), so that a start is matched
     * with the first arrival of its app; also for the next pages of a task it said yes to, asked
     * before they count as that task's while it stays on top ([MainArrival.sameTask]): a start of
     * an app that has a task already mostly lands in it as a new page, the first arrival of that
     * start. It is the only thing [decide] reads that is not pure.
     */
    class Hand(
        val taps: List<Tap>,
        val launched: (MainArrival) -> Boolean = { false },
    )

    /** What to do about one [arrival]. */
    sealed interface Verdict {
        /** The arrival judged. */
        val arrival: MainArrival

        /** Opened on the main display by the action: moved back to the agent display. */
        data class PullBack(
            override val arrival: MainArrival,
        ) : Verdict

        /** Opened in the app the user is using on the main display: left there, and the model is told. */
        data class InUse(
            override val arrival: MainArrival,
        ) : Verdict
    }

    /**
     * Whether an event of [eventType] on the main display shows the user's own hand there: a click,
     * a long click, or the system's start of a touch, which does not need the app to send a click.
     */
    fun isUserTap(eventType: Int): Boolean =
        when (eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START,
            -> true

            else -> false
        }

    /**
     * The verdicts on [arrivals] for [watch], one per task (its last arrival that has one), in the
     * order of those arrivals. [ownPackage], this app, and [homePackages] are never spills, nor is
     * a task started with this app; arrivals of [homePackages] are the user going home; [user] is
     * the user's hand on the main display.
     */
    fun decide(
        arrivals: List<MainArrival>,
        watch: Watch,
        ownPackage: String,
        homePackages: Set<String>,
        user: Hand,
    ): List<Verdict> {
        val userTaps = user.taps
        val ordered = arrivals.sortedBy { it.at }
        val homeReturns = ordered.filter { it.packageName in homePackages }.map { it.at }
        val excluded = homePackages + ownPackage
        val verdicts = LinkedHashMap<Int, Verdict>()
        // The tasks on top that this app started for the user: their next pages are theirs too.
        val launchedTasks = HashSet<Int>()
        for (arrival in ordered) {
            // Asked first, of every arrival read, so that this app's start is matched with the first
            // arrival of its app, also one outside the watch or that is no spill, in a task started
            // with this app, or a next page of a task this app started. A task on top again after
            // another app is asked again.
            val launched = user.launched(arrival) || (arrival.sameTask && arrival.taskId in launchedTasks)
            if (launched) launchedTasks += arrival.taskId else launchedTasks -= arrival.taskId
            // A task started with this app: its page opened another app's in its own task, the user's link.
            val inOwnTask = arrival.basePackage == ownPackage
            if (inOwnTask || outside(arrival, watch) || notAnAppOpened(arrival, excluded)) continue
            if (launched || openedByTheUser(arrival, watch, userTaps, homeReturns)) {
                // The user opened it again: what of its task spilled before is theirs now.
                if (verdicts[arrival.taskId] is Verdict.PullBack) verdicts.remove(arrival.taskId)
            } else {
                verdict(arrival, watch, userTaps)?.let { verdict ->
                    verdicts.remove(arrival.taskId)
                    verdicts[arrival.taskId] = verdict
                }
            }
        }
        return verdicts.values.toList()
    }

    /** The verdict on [arrival], an app opened within [watch] the user did not open. */
    private fun verdict(
        arrival: MainArrival,
        watch: Watch,
        userTaps: List<Tap>,
    ): Verdict? =
        when {
            // The user taps it already: it is theirs now.
            tappedSince(arrival, userTaps) -> Verdict.InUse(arrival)

            arrival.taskId == watch.topBefore -> if (arrival.sameTask) Verdict.InUse(arrival) else null

            else -> Verdict.PullBack(arrival)
        }

    /**
     * Whether the user tapped [arrival]'s app at or after it came up, among [userTaps]: it is theirs
     * now, and left with them ([Verdict.InUse]).
     */
    fun tappedSince(
        arrival: MainArrival,
        userTaps: List<Tap>,
    ): Boolean = userTaps.any { it.at >= arrival.at && it.packageName == arrival.packageName }

    private fun outside(
        arrival: MainArrival,
        watch: Watch,
    ): Boolean = !watch.covers(arrival.at)

    private fun notAnAppOpened(
        arrival: MainArrival,
        excluded: Set<String>,
    ): Boolean =
        when {
            arrival.packageName == null -> true
            !arrival.standard -> true
            arrival.packageName in excluded -> true
            arrival.from != NEW && arrival.from != MAIN -> true
            else -> arrival.now != MAIN
        }

    // Going home first and opening the app from there or from the notifications leaves no click
    // of the app to see; the home app's arrival shows it.
    private fun openedByTheUser(
        arrival: MainArrival,
        watch: Watch,
        userTaps: List<Tap>,
        homeReturns: List<Long>,
    ): Boolean {
        val within = watch.since..arrival.at
        return homeReturns.any { it in within } || userTaps.any { it.at in within }
    }
}
