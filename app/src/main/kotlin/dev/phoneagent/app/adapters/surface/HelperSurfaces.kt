package dev.phoneagent.app.adapters.surface

import android.util.Log
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.HelperSource
import dev.phoneagent.app.helper.isSameHelper
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * [SurfaceManager] over the privileged helper (WP14 design §1): one agent display per task, made on
 * first use ([DisplayMaker]) and kept until [release], at most [SurfaceConfig.maxDisplays] at once.
 *
 * [capability] follows [source] and the accessibility service ([SurfaceDevice.accessibility]),
 * watched on [scope]: before Android 14 it is API_TOO_OLD whatever the helper; without a helper, or
 * without the service, PRIVILEGE_NOT_READY; each new helper and each new connection of the service
 * (bound anew, or back after the system restarted it) is probed once ([SurfaceProber]), Unknown
 * meanwhile. No probe runs while a task uses an agent display (design §5.1): a service that
 * connects again then leaves it PRIVILEGE_NOT_READY, and the probe runs once no task holds a
 * display; a display is made only with the helper and the service last probed.
 *
 * [reprobe] probes the helper and the service connected now again, also when they were probed
 * already (the setup's "probe again", WP15 B); as any probe, not while a task uses an agent display.
 *
 * Each probe runs in its own job on `scope` ([ProbeRuns]). A change to another helper or connection
 * cancels it without waiting for it; a change that leaves both as they are leaves it alone. Its
 * result is published under the lock, only while its helper and connection are still current. A
 * failure other than cancellation, in the probe or while following a change, is PROBE_FAILED naming
 * only the exception's class ([failedWith]), and the next change is followed as usual.
 * [agentDisplay] waits for a probe under way at most [SurfaceConfig.capabilityWaitMs], then gives
 * PRIVILEGE_NOT_READY; it gives that too for a display whose helper changed while it was made,
 * whose frames it closes (the task is not sent on [lost]: it never had the display).
 *
 * Displays belong to the helper that made them, told apart by its connection
 * ([dev.phoneagent.app.helper.isSameHelper]: a new helper that got the old one's pid is another
 * one): when it goes or another one comes, they are gone with it; their frames are closed, their
 * tasks sent on [lost], every later call for them fails as unavailable, and [release] only forgets
 * them. A service that goes leaves them alone.
 *
 * Mutes: each package [started] on a task's display is muted until [release]; a handoff lifts
 * them while the app is with the user ([TaskMoves]), and a package that shows on the main display
 * outside a handoff ([shownOnMain]) is unmuted and forgotten. The helper reads each mute and unmute
 * back and says what it did ([dev.phoneagent.app.helper.MuteAnswer]); the display records what that
 * says of the sound ([MuteState]): a mute not done leaves the package as it was, one the system
 * dropped leaves its sound on and sets [muteUnavailable], one the helper cannot confirm may have
 * muted; an unmute counts only once done. A helper that has begun to shut down mutes nothing more
 * and still unmutes. [release] unmutes every one whose sound may still be off, a forgotten one
 * whose unmute was not confirmed too. The packages that may still be muted on displays lost with a
 * helper that went are [mutedOnLostDisplays] until a helper comes again, and those a release left
 * that way are [mutedAfterRelease]. The helper mutes per package, not per display, and each display
 * keeps its own record: with two displays ([SurfaceConfig.maxDisplays] above 1) that share a
 * package, releasing one unmutes it in the helper while the other still counts it muted.
 * Same-package reference counting across displays is needed before more than one display is
 * enabled; with the default of one, it cannot happen.
 *
 * Handoffs: one at a time across tasks (D12); a second one fails before anything moves.
 *
 * [unprobedDisplay] makes a display without the probe, for the debug diagnosis of what the probe
 * checks; it is held, counted and given back like any other.
 */
@Suppress("TooManyFunctions") // The port's four, the calls the app wires, the follow steps: one lock, one state.
internal class HelperSurfaces(
    private val source: HelperSource,
    private val device: SurfaceDevice,
    scope: CoroutineScope,
    val config: SurfaceConfig = SurfaceConfig(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SurfaceManager {
    private val state = MutableStateFlow<SurfaceCapability>(SurfaceCapability.Unknown)
    override val capability: StateFlow<SurfaceCapability> = state.asStateFlow()

    /** The helper and the service [state] was probed with; `null` when [state] is not a probe's result. */
    @Volatile
    private var probed: Probe? = null

    /** Whether [reprobe] asked for a probe that has not been put under way yet. */
    @Volatile
    private var probeAgain = false

    private val lostTasks =
        MutableSharedFlow<TaskId>(extraBufferCapacity = LOST_KEPT, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Tasks whose display went with its helper (app-internal, design §7: the run is ended). */
    val lost: SharedFlow<TaskId> = lostTasks.asSharedFlow()

    private val leftMuted = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Packages that may still be muted on agent displays lost with a helper that went, while no
     * helper has come since (WP14 r1 B-S6): a helper restores its mutes when it exits, but one that
     * was killed leaves them set (PLAY_AUDIO ignored, kept over a reboot) until a helper starts
     * again, which restores them from its ledger. A package is in it while the helper last
     * confirmed it muted, did not answer the last call about it, or answered a mute of it as
     * uncertain (it may have written), also after it was forgotten
     * ([HeldDisplay.maybeMuted]); one confirmed unmuted is not, nor is one whose unmute was then
     * not done, nor one whose mute the system dropped. Empty while a helper is connected. For the
     * UI to tell the user (D segment).
     */
    val mutedOnLostDisplays: StateFlow<Set<String>> = leftMuted.asStateFlow()

    private val mutesDropped = MutableStateFlow(false)

    /**
     * True once the helper said the system dropped a mute ([dev.phoneagent.app.helper.MuteAnswer.IGNORED]):
     * this phone does not let the helper mute apps, so the apps on agent displays can be heard. It
     * stays true for the process. For the UI to tell the user.
     */
    val muteUnavailable: StateFlow<Boolean> = mutesDropped.asStateFlow()

    private val releaseLeft = MutableStateFlow<Set<String>>(emptySet())

    /** Guarded by [mutex]: the helper whose displays left [releaseLeft]; `null` when none did. */
    private var releasedBy: HelperCore? = null

    /**
     * Packages that may still be muted after their display was released ([HeldDisplay.maybeMuted]
     * once [release] is done): the helper did not confirm the unmute (it answered other than done,
     * or the call was not answered), or it was gone before the release, so none was asked. They
     * stay while that helper is connected or none is; a package leaves once an unmute of it is
     * confirmed on any display, and all leave once another helper is connected, which restores
     * them from its ledger. A display released while another helper is connected leaves none. For
     * the UI to tell the user, with [mutedOnLostDisplays].
     */
    val mutedAfterRelease: StateFlow<Set<String>> = releaseLeft.asStateFlow()

    private val prober = SurfaceProber(device, config)

    /** Guarded by [mutex]. */
    private val probes = ProbeRuns(scope, io, prober)

    /**
     * What the last probe's window check saw: how many windows on the probe display, after how
     * long, or why it failed (also in logcat; [SurfaceCapability.Available] has no detail).
     */
    val lastWindowCheck: String? get() = prober.lastWindowCheck
    private val maker =
        DisplayMaker(device, config) { packageName, state ->
            if (state == MuteState.DROPPED) mutesDropped.value = true
            if (state == MuteState.UNMUTED) releaseLeft.update { it - packageName }
        }
    private val moves = TaskMoves(io, config)

    /** Structural changes and moves; [held] is also read without it. */
    private val mutex = Mutex()
    private val held = ConcurrentHashMap<TaskId, HeldDisplay>()
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val limitReached = "the limit of ${config.maxDisplays} agent display(s) at once is reached"
    private val stillProbing =
        SurfaceAllocation.Unavailable(
            SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
            "the privileged helper and the accessibility service were still being probed after " +
                "${config.capabilityWaitMs} ms",
        )

    init {
        source.onChange { changes.trySend(Unit) }
        changes.trySend(Unit)
        scope.launch(io) { device.accessibility.collect { changes.trySend(Unit) } }
        scope.launch(io) { changes.consumeEach { followed() } }
    }

    override suspend fun agentDisplay(task: TaskId): SurfaceAllocation {
        val known =
            withTimeoutOrNull(config.capabilityWaitMs) { state.first { it != SurfaceCapability.Unknown } }
                ?: return stillProbing
        return mutex.withLock {
            val mine = held[task]
            if (mine != null && !mine.gone) return@withLock SurfaceAllocation.Ready(mine.ref)
            held.remove(task)
            val helper = source.current()
            when {
                known is SurfaceCapability.Unavailable -> {
                    SurfaceAllocation.Unavailable(known.reason, known.detail)
                }

                helper == null || probed?.isFor(helper, device.accessibility.value) != true -> {
                    NOT_READY
                }

                else -> {
                    madeFor(task, helper, maker.agentShape())
                }
            }
        }
    }

    /**
     * A display for [task] of [shape] on the helper connected now, made without the capability
     * probe: for the debug diagnosis of what the probe checks. Otherwise like [agentDisplay]'s: at
     * most [SurfaceConfig.maxDisplays] with theirs, held until [release], found by [displayOf], and
     * the one [task] holds already given again.
     */
    suspend fun unprobedDisplay(
        task: TaskId,
        shape: DisplayShape,
    ): SurfaceAllocation =
        mutex.withLock {
            val mine = held[task]
            if (mine != null && !mine.gone) return@withLock SurfaceAllocation.Ready(mine.ref)
            held.remove(task)
            val helper = source.current() ?: return@withLock NOT_READY
            madeFor(task, helper, shape)
        }

    /** Under [mutex]: a new display of [shape] on [helper], held for [task], unless the limit is reached. */
    private suspend fun madeFor(
        task: TaskId,
        helper: HelperCore,
        shape: DisplayShape,
    ): SurfaceAllocation {
        if (held.values.count { !it.gone } >= config.maxDisplays) {
            return SurfaceAllocation.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, limitReached)
        }
        val (allocation, display) = withContext(NonCancellable) { maker.make(helper, shape) }
        return when {
            display == null -> {
                allocation
            }

            !helper.isSameHelper(source.current()) -> {
                // The helper changed while it was made: the display went with the old one.
                display.frames.close()
                NOT_READY
            }

            else -> {
                held[task] = display
                allocation
            }
        }
    }

    override suspend fun release(task: TaskId) {
        mutex.withLock {
            val display = held.remove(task) ?: return@withLock
            val helper = source.current()
            val live = !display.gone && display.helper.isSameHelper(helper)
            if (live) released(display.helper, display.displayId)
            display.frames.close()
            if (live) display.unmuteAll()
            // One gone is reported by the follow that marked it; another helper restores what is left.
            if (!display.gone && (live || helper == null)) leftByRelease(display)
        }
        // A probe put off while this display was in use may be due now.
        changes.trySend(Unit)
    }

    /** Under [mutex]: what [display], just released, leaves maybe muted, kept with its helper. */
    private fun leftByRelease(display: HeldDisplay) {
        val left = display.maybeMuted()
        if (left.isEmpty()) return
        releasedBy = display.helper
        releaseLeft.update { it + left }
    }

    override suspend fun handToUser(
        task: TaskId,
        kind: HandoffKind,
    ): HandoffTicket {
        currentCoroutineContext().ensureActive()
        return mutex.withLock {
            val display = held.live(task, source)
            if (held.values.any { it.handed != null }) {
                throw ScreenUnavailableException("another app is with the user; one handoff at a time")
            }
            // What the user does on the main display from now on is not the last action's.
            display.spills.clear()
            // The task moved and the packages that go with it are one answer of the helper, from
            // one read of the task list; the windows are not read.
            moves.handOut(display, task, kind)
        }
    }

    /**
     * Takes [ticket]'s app back ([TaskMoves.bringBack]); a caller already cancelled moves nothing
     * and keeps its ticket (a take-back cut off by the runtime goes through its own non-cancellable
     * call). One cancelled once it holds the lock, while the move back waits for io included, moves
     * nothing either, and the handoff is closed: the app stays with the user, its packages
     * forgotten ([TaskMoves]; the runtime does not try a take-back that began again). Returns only
     * while the helper that made the display is still the connected one: one that changed meanwhile
     * took the display, and the app on it, with it, so where the app is is unknown (a plain
     * [IOException], not a [ScreenUnavailableException]), and that helper, being retired, is not
     * asked to mute the app's packages again. `display.gone` cannot tell yet: [follow] sets it
     * under the lock this holds.
     */
    override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef {
        currentCoroutineContext().ensureActive()
        return mutex.withLock {
            val display = held.live(ticket.task, source)
            val token = ticket.token.toIntOrNull()
            if (token == null || token != display.handed || ticket.from != display.ref) {
                throw ScreenUnavailableException("this handoff is not open: taken back already, or not this task's")
            }
            val connected = { display.helper.isSameHelper(source.current()) }
            // Handed until the move back is over: an app of it that shows on the main display
            // meanwhile is still the handoff's (shownOnMain), and is muted again with the rest.
            try {
                moves.bringBack(display, token, connected)
            } finally {
                display.handed = null
            }
            if (!connected()) {
                throw IOException("the helper changed while the app was taken back; the agent display went with it")
            }
            ticket.from
        }
    }

    /** Mutes [packageName], just started on [task]'s display (`HelperScreenSystem`'s `onStarted`). */
    fun started(
        task: TaskId,
        packageName: String,
    ) {
        held[task]?.takeIf { !it.gone }?.mute(packageName)
    }

    /**
     * Unmutes and forgets [packageName] when a window of it shows on the main display: the user
     * opened it there. Not while a handoff is open, its take-back's move included: the take-back
     * mutes the task's packages again.
     */
    fun shownOnMain(packageName: String) {
        held.values.filter { !it.gone && it.handed == null }.forEach { it.forget(packageName) }
    }

    /**
     * Probes the helper and the service connected now again, also when they were probed already:
     * the next change followed forgets what they were probed with, and the capability is Unknown
     * until the new probe ends. While a task uses an agent display that waits, the capability as it
     * is, until no task does; a probe under way for them is kept. Returns at once.
     */
    fun reprobe() {
        probeAgain = true
        changes.trySend(Unit)
    }

    /** [task]'s display, its helper and frames, for its screen port; `null` when it has none. */
    fun displayOf(task: TaskId): HeldDisplay? = held[task]?.takeIf { !it.gone }

    /** The tasks holding a display not released and not gone; the debug self-checks keep off them. */
    val holders: Set<TaskId> get() = held.filterValues { !it.gone }.keys

    /** Follows one change; a failure other than cancellation is PROBE_FAILED naming its class. */
    @Suppress("TooGenericExceptionCaught") // Helper, system and vendor code may throw anything; following goes on.
    private suspend fun followed() {
        try {
            follow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (broken: Exception) {
            mutex.withLock { publish(null, failedWith("following the helper and the service", broken)) }
        }
    }

    private suspend fun follow() {
        val helper = source.current()
        val host = device.accessibility.value
        mutex.withLock {
            val gone = held.goneUnless(helper, lostTasks)
            // A helper that starts restores whatever an earlier one left muted. Asked only while
            // none is connected: a mute in flight on another thread holds its display's lock until
            // the old helper answers, and a new helper is not to wait for that.
            leftMuted.value = if (helper == null) leftMuted.value + gone.flatMap { it.maybeMuted() } else emptySet()
            if (helper != null && !helper.isSameHelper(releasedBy)) {
                releasedBy = null
                releaseLeft.value = emptySet()
            }
            if (probeAgain && held.values.none { !it.gone }) {
                probeAgain = false
                probed = null
            }
            probes.follow(dueProbe(helper, host)) { probe, result ->
                // Only while its helper and connection are still the current ones; else Unknown
                // stays, and the follow queued for that change goes on from there.
                val current =
                    mutex.withLock {
                        val still = probe.isFor(source.current(), device.accessibility.value)
                        if (still) publish(probe, result)
                        still
                    }
                val note = if (current) "" else " (not published: the helper or the service changed)"
                Log.i(HeldDisplay.TAG, "helper ${probe.helper.pid}: $result$note; ${prober.lastWindowCheck}")
            }
        }
    }

    /**
     * Publishes what [helper] and [host] give, under [mutex]: the reason when no probe may run, or
     * Unknown when one is due, which it returns; `null` and nothing published when they were probed.
     */
    private fun dueProbe(
        helper: HelperCore?,
        host: ScreenHost?,
    ): Probe? {
        val due = if (helper != null && host != null) Probe(helper, host) else null
        val unavailable =
            when {
                device.sdk < MIN_SDK -> {
                    val tooOld = "agent displays need Android 14 (API $MIN_SDK); this device runs API ${device.sdk}"
                    SurfaceCapability.Unavailable(SurfaceUnavailableReason.API_TOO_OLD, tooOld)
                }

                due == null -> {
                    val missing = if (helper == null) NO_HELPER else NO_SERVICE
                    SurfaceCapability.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, missing)
                }

                probed?.isFor(due.helper, due.host) == true -> {
                    return null
                }

                held.values.any { !it.gone } -> {
                    SurfaceCapability.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, IN_USE)
                }

                else -> {
                    null
                }
            }
        publish(null, unavailable ?: SurfaceCapability.Unknown)
        return due.takeIf { unavailable == null }
    }

    private fun publish(
        probe: Probe?,
        capability: SurfaceCapability,
    ) {
        probed = probe
        state.value = capability
    }

    private companion object {
        /** Android 14: displays the helper makes are tracked by accessibility from then on (D2). */
        const val MIN_SDK = 34
        const val LOST_KEPT = 16
        const val NO_HELPER = "the privileged helper is not connected"
        const val NO_SERVICE = "the accessibility service is not connected; agent displays are probed again once it is"
        const val IN_USE =
            "the accessibility service connected again; agent displays are probed again once no task uses one"
        val NOT_READY =
            SurfaceAllocation.Unavailable(
                SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                "the privileged helper or the accessibility service changed or is not connected; " +
                    "they are probed again first",
            )
    }
}

/**
 * Marks the displays of every helper but [helper] gone ([isSameHelper]): frames closed, tasks sent
 * on [lost]. The displays it marked; it does not take their locks.
 */
private fun Map<TaskId, HeldDisplay>.goneUnless(
    helper: HelperCore?,
    lost: MutableSharedFlow<TaskId>,
): List<HeldDisplay> {
    val marked = ArrayList<HeldDisplay>()
    for ((task, display) in this) {
        if (display.gone || display.helper.isSameHelper(helper)) continue
        display.gone = true
        display.frames.close()
        marked += display
        lost.tryEmit(task)
    }
    return marked
}

/** [task]'s display, while the helper that made it is the one connected. */
private fun Map<TaskId, HeldDisplay>.live(
    task: TaskId,
    source: HelperSource,
): HeldDisplay {
    val display = this[task] ?: throw ScreenUnavailableException("the task has no agent display")
    if (display.gone || !display.helper.isSameHelper(source.current())) {
        throw ScreenUnavailableException("the helper that made the agent display is gone")
    }
    return display
}
