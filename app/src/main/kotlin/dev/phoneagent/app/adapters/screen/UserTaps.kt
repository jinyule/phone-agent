/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit d756686,
 * app/src/main/java/com/wangzan101/mika/cap/phone/a11y/AndroidScreen.kt).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: the recording of the user's taps on the main display
 * (watchUserTaps) rewritten in English as a class fed by the accessibility service; every tap is
 * kept at its event time; this app starting another app for the user is kept as a tap too.
 */
package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityEvent

/**
 * The user's taps on the main display, for [SpillJudge] (WP14 design §4.2): an event that
 * [SpillJudge.isUserTap] on display 0 that happens before the end a watch asked for
 * ([recordUntil]). Only its time and package are kept, at most [KEPT] (the oldest go first), in
 * memory; nothing of them is logged. A click in [ownPackage] is not kept: this app's own controls
 * are not the user opening another app; the system's touch events carry no such package. This app
 * starting another app for the user is kept, as a tap in [ownPackage] ([ownLaunch]).
 * Thread-safe.
 */
internal class UserTaps(
    private val ownPackage: String,
) {
    /** Guarded by itself. */
    private val taps = ArrayDeque<SpillJudge.Tap>()

    /** Guarded by [taps]: taps after it are not kept. */
    private var until = Long.MIN_VALUE

    /** Keeps the taps that happen up to [untilUptimeMs]; an end earlier than one asked for does not shorten it. */
    fun recordUntil(untilUptimeMs: Long) {
        synchronized(taps) { until = maxOf(until, untilUptimeMs) }
    }

    /** Keeps [event] when it is a tap of the user on the main display (see the class). */
    fun offer(event: A11yEvent) {
        val touch = event.type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
        val tap =
            event.displayId == SpillJudge.MAIN && SpillJudge.isUserTap(event.type) &&
                (touch || event.packageName != ownPackage)
        if (!tap) return
        synchronized(taps) { if (event.at <= until) kept(SpillJudge.Tap(event.at, event.packageName)) }
    }

    /** Guarded by [taps]. */
    private fun kept(tap: SpillJudge.Tap) {
        taps.addLast(tap)
        while (taps.size > KEPT) taps.removeFirst()
    }

    /**
     * This app starts another app on the main display for the user at [at] (a link on its own page):
     * kept as the user's hand, a tap in [ownPackage], up to the end a watch asked for like a tap.
     * Never for the agent's own starts. [revokeOwnLaunch] when the start fails.
     */
    fun ownLaunch(at: Long) {
        synchronized(taps) { if (at <= until) kept(SpillJudge.Tap(at, ownPackage)) }
    }

    /** The start [ownLaunch] kept at [at] failed: it is no sign of the user's hand. */
    fun revokeOwnLaunch(at: Long) {
        synchronized(taps) { taps.remove(SpillJudge.Tap(at, ownPackage)) }
    }

    /** The taps kept, oldest first. */
    fun recent(): List<SpillJudge.Tap> = synchronized(taps) { taps.toList() }

    internal companion object {
        /** How many taps are kept at most. */
        const val KEPT: Int = 32
    }
}
