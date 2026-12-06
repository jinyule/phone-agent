/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit d756686,
 * app/src/main/java/com/wangzan101/mika/cap/phone/a11y/AndroidScreen.kt).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: the recording of the user's taps on the main display
 * (watchUserTaps) rewritten in English as a class fed by the accessibility service; every tap is
 * kept at its event time; this app starting another app for the user is kept apart, for that
 * app's first arrival only.
 */
package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityEvent
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.MainArrival

/**
 * The user's taps on the main display, for [SpillJudge] (WP14 design §4.2): an event that
 * [SpillJudge.isUserTap] on display 0 that happens before the end a watch asked for
 * ([recordUntil]). Only its time and package are kept, at most [KEPT] (the oldest go first), in
 * memory; nothing of them is logged. A click in [ownPackage] is not kept: this app's own controls
 * are not the user opening another app; the system's touch events carry no such package. This app
 * starting another app for the user is kept apart ([ownLaunch], whose caller is not wired yet): it
 * vouches only for that app's first arrival. Thread-safe.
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

    /** Guarded by [taps]: this app's starts for the user, oldest first, at most [LAUNCHES_KEPT]. */
    private val launches = ArrayDeque<OwnLaunch>()

    /** Guarded by [taps]: the arrival each of [launches] was matched with ([launchedForUser]). */
    private val matched = HashMap<OwnLaunch, ArrivalId>()

    /**
     * This app starts [packageName] on the main display for the user at [at] (`uptimeMillis`).
     * The caller is not wired yet (a todo): no code of this app calls this, so what follows is
     * reached in tests only. The caller to come:
     * - records neither the agent's own starts nor this app's own package: this app's own pages
     *   are matched with starts too, and would use it up ([SpillJudge.Hand.launched]);
     * - for each start it makes for the user, reads [at], then records the start here, on the
     *   instance the spill watch reads, and only then calls the start API; never once the start
     *   returns: a verdict in between can move the app back and mute it, and no later read undoes
     *   that;
     * - records as [packageName] the package of the Activity that shows the page, not the one the
     *   Intent names: an app's details page names the app viewed (`package:`) and is shown by
     *   Settings, so it records the Settings package;
     * - revokes the result ([revoke]) when that start fails; with fallbacks, records each try on
     *   its own and revokes each one as it fails, not once all of them are over.
     *
     * Kept whether or not a watch is open, and not as a tap: it vouches only for the first arrival
     * of [packageName] within the time [launchedForUser] is given, and not for other apps. At most
     * [LAUNCHES_KEPT] are kept, the oldest go first.
     * An accepted gap (phase1 §3.8): when this app never reads the app's first arrival, the start
     * vouches for the first one of [packageName] it reads later that fits. The helper does not
     * record an arrival that comes up between two watches, with no query in its grace after the
     * first, nor one whose page comes up and goes again within a watch between two of the helper's
     * samples; and this app does not read one recorded within a watch after the action's own read,
     * with no other act or snapshot while the watch is open: the next watch reads only from its
     * own start on. A read again from the last watch's start (a todo) would get back only what the
     * helper recorded. Whether a watch is open as the app starts does not matter.
     */
    fun ownLaunch(
        at: Long,
        packageName: String,
    ): OwnLaunch {
        val launch = OwnLaunch(at, packageName)
        synchronized(taps) {
            launches.addLast(launch)
            while (launches.size > LAUNCHES_KEPT) matched.remove(launches.removeFirst())
        }
        return launch
    }

    /**
     * The start [launch] stands for failed: from now on it vouches for no arrival, also not for
     * one it was matched with. Revoking it again, or one no longer kept, does nothing. Called as
     * soon as the start fails, for each try of one with fallbacks ([ownLaunch]).
     */
    fun revoke(launch: OwnLaunch) {
        synchronized(taps) {
            launches.remove(launch)
            matched.remove(launch)
        }
    }

    /**
     * Whether [arrival], numbered by [helper], came from one of this app's
     * starts for the user ([ownLaunch]): one that fits it, matched with it already, or else the
     * oldest one not matched yet that fits it. A start fits an arrival whose package is its own
     * (the arrival's top page's or its task's: the caller records the package of the Activity that
     * shows the page, [ownLaunch]) and that came up ([MainArrival.at]: however late it is read) at
     * most [validMs] after it started. That one is matched with it from now on, by the
     * helper's connection ([HelperCore.connection]) and the arrival's number, so the same arrival
     * read again is still answered yes, and any other arrival of that package no. Called for the
     * arrivals oldest first, the first one is the one matched; the read again before a move asks
     * for one spill at a time, an accepted gap (phase1 §3.8). An arrival of another helper is never
     * taken for one matched before, also when that helper got the old one's pid and numbers its
     * arrivals the same: that start does not vouch for it, another one can, as for any arrival not
     * matched yet.
     */
    fun launchedForUser(
        arrival: MainArrival,
        helper: HelperCore,
        validMs: Long,
    ): Boolean {
        val id = ArrivalId(helper.connection, arrival.seq)
        val packages = setOfNotNull(arrival.packageName, arrival.basePackage)
        return synchronized(taps) {
            val again =
                matched.entries.any { (launch, matchedId) ->
                    matchedId.isSame(id) &&
                        launch.fits(arrival, packages, validMs)
                }
            if (again) {
                true
            } else {
                val launch =
                    launches.firstOrNull { launch -> launch !in matched && launch.fits(arrival, packages, validMs) }
                if (launch != null) matched[launch] = id
                launch != null
            }
        }
    }

    /** The taps kept, oldest first. */
    fun recent(): List<SpillJudge.Tap> = synchronized(taps) { taps.toList() }

    internal companion object {
        /** How many taps are kept at most. */
        const val KEPT: Int = 32

        /** How many of this app's starts for the user are kept at most. */
        const val LAUNCHES_KEPT: Int = 8
    }
}

/**
 * This app starting [packageName] for the user at [at] ([UserTaps.ownLaunch]); the handle to
 * [UserTaps.revoke] it with. Each start is its own, also when another one has the same fields.
 */
internal class OwnLaunch(
    val at: Long,
    val packageName: String,
) {
    /** Whether this start can be what brought up [arrival], of [packages]: its app, at most [validMs] after it. */
    fun fits(
        arrival: MainArrival,
        packages: Set<String>,
        validMs: Long,
    ): Boolean = packageName in packages && arrival.at - at in 0..validMs
}

/** An arrival as [UserTaps] matches it: the helper's connection and the helper's number of it. */
private class ArrivalId(
    private val connection: Any,
    private val seq: Long,
) {
    /** Whether [other] is this arrival: the same connection, by identity, and the same number. */
    fun isSame(other: ArrivalId): Boolean = other.connection === connection && other.seq == seq
}
