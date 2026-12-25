package dev.phoneagent.app.adapters.surface

import android.util.Log
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.adapters.screen.TaskLeases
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * [SurfaceManager] over the privileged helper: one agent display per task, made on first use
 * ([DisplayMaker]) and kept until [release], at most [SurfaceConfig.maxDisplays] at once.
 *
 * [capability] follows [source] and the accessibility service ([SurfaceDevice.accessibility]),
 * watched on [scope]: before Android 14 it is API_TOO_OLD whatever the helper; without a helper, or
 * without the service, PRIVILEGE_NOT_READY; each new helper and each new connection of the service
 * (bound anew, or back after the system restarted it) is probed once ([SurfaceProber]), Unknown
 * meanwhile. No probe runs while a task uses an agent display: a service that connects again then
 * leaves it PRIVILEGE_NOT_READY, and the probe runs once no task holds a display; a display is made
 * only with the helper and the service last probed.
 *
 * [reprobe] probes the helper and the service connected now again, also when they were probed
 * already (the setup's "probe again"); as any probe, not while a task uses an agent display.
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
 * [scope] has to live as long as the process: the close of a take-back refused while a screen
 * call held the task lease runs on it ([closeWhenFree]). A close that [scope]'s cancellation keeps
 * from starting leaves the handoff open, the task lease held and the handoff's place taken; one
 * already started still settles them and gives the lease back.
 *
 * [unprobedDisplay] makes a display without the probe, for the debug diagnosis of what the probe
 * checks; it is held, counted and given back like any other.
 */
@Suppress("TooManyFunctions") // The port's four, the calls the app wires, the follow steps: one lock, one state.
internal class HelperSurfaces(
    private val source: HelperSource,
    private val device: SurfaceDevice,
    private val scope: CoroutineScope,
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

    /** Tasks whose display went with its helper (the app ends their runs). */
    val lost: SharedFlow<TaskId> = lostTasks.asSharedFlow()

    private val leftMuted = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Packages that may still be muted on agent displays lost with a helper that went, while no
     * helper has come since: a helper restores its mutes when it exits, but one that was killed
     * leaves them set (PLAY_AUDIO ignored, kept over a reboot) until a helper starts again, which
     * restores them from its ledger. A package is in it while the helper last confirmed it muted,
     * did not answer a mute of it, or answered a mute of it as uncertain (it may have written),
     * also after it was forgotten ([HeldDisplay.maybeMuted]); one confirmed unmuted is not, nor is
     * one whose unmute was then not done, nor one whose mute the system dropped. Empty while a
     * helper is connected. For the UI to tell the user.
     */
    val mutedOnLostDisplays: StateFlow<Set<String>> = leftMuted.asStateFlow()

    private val mutesDropped = MutableStateFlow(false)

    /**
     * True once the helper said the system dropped a mute ([dev.phoneagent.app.helper.MuteAnswer.IGNORED]):
     * this phone does not let the helper mute apps, so the apps on agent displays can be heard. It
     * stays true for the process. For the UI to tell the user.
     */
    val muteUnavailable: StateFlow<Boolean> = mutesDropped.asStateFlow()

    private val releaseMutes = ReleasedMutes()

    /**
     * Packages that may still be muted after their display was released ([HeldDisplay.maybeMuted]
     * once [release] is done): the helper did not confirm the unmute (it answered other than done,
     * or the call was not answered), or it was gone before the release, so none was asked. They
     * stay while that helper is connected or none is; a package leaves once an unmute of it is
     * confirmed on any display, and all leave once another helper is connected, which restores
     * them from its ledger. A display released while another helper is connected leaves none. For
     * the UI to tell the user, with [mutedOnLostDisplays].
     */
    val mutedAfterRelease: StateFlow<Set<String>> = releaseMutes.packages

    private val prober = SurfaceProber(device, config)

    /** Guarded by [mutex]. */
    private val probes = ProbeRuns(scope, io, prober)

    /**
     * What the last probe's window check saw: how many windows on the probe display, after how
     * long, or why it failed (also in logcat; [SurfaceCapability.Available] has no detail).
     */
    val lastWindowCheck: String? get() = prober.lastWindowCheck
    private val maker =
        DisplayMaker(device, config) { helper, packageName, state ->
            if (state == MuteState.DROPPED) mutesDropped.value = true
            if (state == MuteState.UNMUTED) releaseMutes.unmuted(helper, packageName)
        }
    private val moves = TaskMoves(io, config)
    private val taskLeases = TaskLeases()

    /** Shared by a task's screen ports and both directions of its handoff. */
    fun taskLease(task: TaskId): TaskLeases.Lease = taskLeases.forTask(task)

    /** Display ownership and handoff reservations. Handoff IPC runs outside this lock. */
    private val mutex = Mutex()
    private val held = ConcurrentHashMap<TaskId, HeldDisplay>()

    /** Set under [mutex] before a move starts, until its device work and handoff bookkeeping return. */
    @Volatile
    private var moving: HeldDisplay? = null

    /** The task [moving] was reserved for, also once that task holds another display. Guarded by [mutex]. */
    private var movingTask: TaskId? = null

    /** Lost mutes to read once that display's in-flight move or deferred release finishes. */
    private val lostMutesPending = mutableSetOf<HeldDisplay>()

    /** Most recent connected helper seen by [follow], also kept across a disconnect. */
    private var lastHelper: HelperCore? = null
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
        scope.launch(io) { MainDisplaySounds(this@HelperSurfaces, device).follow(this) }
    }

    override suspend fun agentDisplay(task: TaskId): SurfaceAllocation {
        val known =
            withTimeoutOrNull(config.capabilityWaitMs) { state.first { it != SurfaceCapability.Unknown } }
                ?: return stillProbing
        return mutex.withLock {
            allocationOf(task)?.let { return@withLock it }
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
            allocationOf(task)?.let { return@withLock it }
            held.remove(task)
            val helper = source.current() ?: return@withLock NOT_READY
            madeFor(task, helper, shape)
        }

    /** Under [mutex]: a display still held by [task], including one waiting for release. */
    private fun allocationOf(task: TaskId): SurfaceAllocation? {
        val display = held[task]?.takeIf { !it.gone } ?: return null
        return when {
            !display.releasing -> {
                SurfaceAllocation.Ready(display.ref)
            }

            !connected(display) -> {
                null
            }

            else -> {
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the task's display is being released",
                )
            }
        }
    }

    /** Under [mutex]: a new display of [shape] on [helper], held for [task], unless the limit is reached. */
    private suspend fun madeFor(
        task: TaskId,
        helper: HelperCore,
        shape: DisplayShape,
    ): SurfaceAllocation {
        if (held.values.count { !it.gone && it.helper.isSameHelper(helper) } >= config.maxDisplays) {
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

    override suspend fun release(task: TaskId) = release(task, expected = null)

    /** Gives back only [expected] when supplied. An in-flight move finishes its own display's release. */
    suspend fun release(
        task: TaskId,
        expected: HeldDisplay?,
    ) {
        mutex.withLock {
            val display = held[task]?.takeIf { !it.releasing && (expected == null || expected === it) } ?: return
            if (moving === display) {
                display.releasing = true
                return
            }
            held.remove(task)
            leftByRelease(display, cleanDisplay(display).orEmpty())
        }
        changes.trySend(Unit)
    }

    /**
     * Physical release and audio cleanup. Uses only this display's original helper. The packages
     * that may still be muted, for the release to record; `null` when the display was gone (its
     * mutes are the loss's to record) or another helper is connected (it restores them).
     */
    private fun cleanDisplay(display: HeldDisplay): List<String>? {
        if (connected(display)) released(display.helper, display.displayId)
        display.frames.close()
        if (connected(display)) display.unmuteAll()
        val helper = source.current()
        return if (!display.gone && (helper == null || display.helper.isSameHelper(helper))) {
            display.maybeMuted()
        } else {
            null
        }
    }

    /**
     * Under [mutex]: a release can publish its mutes only for the current or last helper. Whether
     * they were published; when not, they are not the release's to record.
     */
    private fun leftByRelease(
        display: HeldDisplay,
        left: List<String>,
    ): Boolean {
        val helper = source.current() ?: lastHelper
        val published = helper == null || display.helper.isSameHelper(helper)
        if (published) releaseMutes.add(display.helper, left)
        return published
    }

    override suspend fun handToUser(
        task: TaskId,
        kind: HandoffKind,
    ): HandoffTicket {
        currentCoroutineContext().ensureActive()
        return taskLease(task).use { handOut(task, kind) }
    }

    private suspend fun handOut(
        task: TaskId,
        kind: HandoffKind,
    ): HandoffTicket {
        val display = reserveHandOut(task)
        try {
            // Main-display activity from the handoff onwards does not belong to the last action.
            display.spills.clear()
            val ticket =
                moves.handOut(display, task, kind) {
                    if (!connected(display) || display.releasing) {
                        throw ScreenUnavailableException("the agent display went away before handoff")
                    }
                }
            if (!connected(display) || display.releasing) {
                throw IOException("the agent display went away while the app was handed out")
            }
            return ticket
        } finally {
            finishMove(task, display)
        }
    }

    private suspend fun reserveHandOut(task: TaskId): HeldDisplay =
        mutex.withLock {
            val display = held.live(task, source)
            if (moving != null || held.values.any { it.acceptsCalls && it.handed != null }) {
                throw ScreenUnavailableException("another app is with the user; one handoff at a time")
            }
            moving = display
            movingTask = task
            display
        }

    /**
     * A caller cancelled before reserving the move keeps its ticket. Cancellation after the
     * reservation and before the move leaves the app with the user and closes the handoff.
     * Once a move has been sent, its answer and audio cleanup settle even if the caller stops
     * waiting for the run. Returns only while the original helper and display are still current.
     * A ticket whose take-back is in flight leaves the place unknown (a plain [IOException]), also
     * once its task was closed, its display went with its helper or its task was given another
     * display meanwhile; another task's ticket naming the same display and Android task is not open.
     */
    override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef {
        currentCoroutineContext().ensureActive()
        val lease = taskLease(ticket.task)
        val (display, token) = reserveTakeBack(ticket, lease)
        try {
            moves.bringBack(display, token) { connected(display) }
            if (!connected(display) || display.releasing) throw takeBackLost()
            return ticket.from
        } catch (unmoved: ScreenUnavailableException) {
            throw if (connected(display)) unmoved else takeBackLost(unmoved)
        } finally {
            closeHandoff(ticket.task, display, lease)
        }
    }

    private suspend fun reserveTakeBack(
        ticket: HandoffTicket,
        lease: TaskLeases.Lease,
    ): Pair<HeldDisplay, Int> =
        mutex.withLock {
            // The ticket of the take-back in flight: the task it was reserved for and that display's handoff.
            val inFlight = moving
            if (inFlight != null && movingTask == ticket.task && inFlight.tokenOf(ticket) != null) {
                throw alreadyMoving()
            }
            val (display, token) = openHandoff(ticket)
            if (moving != null) throw alreadyMoving()
            moving = display
            movingTask = ticket.task
            if (!lease.take { closeWhenFree(ticket.task, display, token, lease) }) {
                throw ScreenUnavailableException("the task's screen is in use by another call")
            }
            display to token
        }

    /** Validates the open handoff under [mutex]. */
    private fun openHandoff(ticket: HandoffTicket): Pair<HeldDisplay, Int> {
        val display = held.live(ticket.task, source)
        val token =
            display.tokenOf(ticket)
                ?: throw ScreenUnavailableException("this handoff is not open: taken back already, or not this task's")
        return display to token
    }

    /** [ticket]'s Android task id while it is this display's open handoff, else `null`. */
    private fun HeldDisplay.tokenOf(ticket: HandoffTicket): Int? =
        ticket.token.toIntOrNull()?.takeIf { it == handed && ticket.from == ref }

    private fun alreadyMoving() = IOException("the app is already being moved; its place is unknown")

    /**
     * A busy take-back leaves the app with the user. The runtime consumes the ticket even on refusal.
     * Runs on [scope] once the screen call gives the task lease up. When [scope]'s cancellation keeps
     * it from starting, the handoff, the task lease and the handoff's place stay taken; once started,
     * it settles them and gives the lease back even if cancelled.
     */
    private fun closeWhenFree(
        task: TaskId,
        display: HeldDisplay,
        token: Int,
        lease: TaskLeases.Lease,
    ) {
        scope.launch(io) {
            try {
                if (connected(display)) display.kept(token)
            } finally {
                closeHandoff(task, display, lease)
            }
        }
    }

    private suspend fun closeHandoff(
        task: TaskId,
        display: HeldDisplay,
        lease: TaskLeases.Lease,
    ) {
        try {
            finishMove(task, display, closeHandoff = true)
        } finally {
            lease.give()
        }
    }

    private fun connected(display: HeldDisplay): Boolean =
        !display.gone && display.helper.isSameHelper(source.current())

    private fun takeBackLost(cause: IOException? = null) =
        IOException("the agent display went away while the app was taken back", cause)

    /** Releases the reservation even after cancellation. A retiring display keeps its capacity until cleanup ends. */
    private suspend fun finishMove(
        task: TaskId,
        display: HeldDisplay,
        closeHandoff: Boolean = false,
    ) = withContext(NonCancellable) {
        finishReservedMove(task, display, closeHandoff)
    }

    private suspend fun finishReservedMove(
        task: TaskId,
        display: HeldDisplay,
        closeHandoff: Boolean,
    ) {
        val release =
            mutex.withLock {
                if (closeHandoff) display.handed = null
                moving = null
                movingTask = null
                display.releasing
            }
        // Mutes the release published as left by it are not reported as lost too; unpublished ones stay the loss's.
        var recorded = false
        try {
            if (release) {
                val left = withContext(io) { cleanDisplay(display) }
                recorded = left != null && mutex.withLock { leftByRelease(display, left) }
            }
        } finally {
            val pending = !recorded && mutex.withLock { display in lostMutesPending }
            val lostMutes = if (pending) withContext(io) { display.maybeMuted() } else emptyList()
            mutex.withLock {
                if (lostMutesPending.remove(display) && source.current() == null) {
                    leftMuted.value = leftMuted.value + lostMutes
                }
                if (release) held.remove(task, display)
            }
            if (release) changes.trySend(Unit)
        }
    }

    /** Mutes [packageName], just started on [task]'s display (`HelperScreenSystem`'s `onStarted`). */
    fun started(
        task: TaskId,
        packageName: String,
    ) {
        displayOf(task)?.mute(packageName)
    }

    /**
     * Unmutes and forgets [packageName] when a window of it showed on the main display at [at]
     * (`uptimeMillis`): the user opened it there. Not when it was muted since
     * ([HeldDisplay.forget]), nor while a handoff is open, its take-back's move included: the
     * take-back mutes the task's packages again. [MainDisplaySounds] calls it.
     */
    fun shownOnMain(
        packageName: String,
        at: Long,
    ) {
        held.values
            .filter { it.acceptsCalls && it !== moving && it.handed == null }
            .forEach { it.forget(packageName, shownAt = at) }
    }

    /**
     * When the window of an action [at] falls in ends ([SpillLedger.endOfWindow]), the latest of the
     * displays'; `null` for none. An app that shows on the main display until then may be moved back.
     */
    fun spillWindowEnd(at: Long): Long? = held.values.mapNotNull { it.spills.endOfWindow(at) }.maxOrNull()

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
    fun displayOf(task: TaskId): HeldDisplay? = held[task]?.takeIf { it.acceptsCalls }

    /**
     * The tasks holding a display not released and not gone; the debug self-checks keep off them. A
     * display whose release waits for a handoff move is not among them, though while it is not gone
     * and its helper is the connected one it still counts toward [SurfaceConfig.maxDisplays].
     */
    val holders: Set<TaskId> get() = held.filterValues { it.acceptsCalls }.keys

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
        mutex.withLock {
            val helper = source.current()
            val host = device.accessibility.value
            val gone = held.goneUnless(helper, lostTasks)
            if (helper == null) {
                // The move owns this display's audio bookkeeping until its last helper call returns.
                val (pending, settled) = gone.partition { it === moving || it.releasing }
                lostMutesPending += pending
                leftMuted.value = leftMuted.value + settled.flatMap { it.maybeMuted() }
            } else {
                lastHelper = helper
                lostMutesPending.clear()
                leftMuted.value = emptySet()
                releaseMutes.clearUnless(helper)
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
        if (!display.releasing) lost.tryEmit(task)
    }
    return marked
}

/** [task]'s display, while the helper that made it is the one connected. */
private fun Map<TaskId, HeldDisplay>.live(
    task: TaskId,
    source: HelperSource,
): HeldDisplay {
    val display =
        this[task]?.takeUnless { it.releasing }
            ?: throw ScreenUnavailableException("the task has no agent display")
    if (display.gone || !display.helper.isSameHelper(source.current())) {
        throw ScreenUnavailableException("the helper that made the agent display is gone")
    }
    return display
}

/** Release records are keyed to the helper whose mutes they describe. No device work under this lock. */
private class ReleasedMutes {
    private val lock = Any()
    private val state = MutableStateFlow<Set<String>>(emptySet())
    private var owner: HelperCore? = null
    val packages: StateFlow<Set<String>> = state.asStateFlow()

    fun add(
        helper: HelperCore,
        left: List<String>,
    ) {
        if (left.isEmpty()) return
        synchronized(lock) {
            val previous = if (helper.isSameHelper(owner)) state.value else emptySet()
            owner = helper
            state.value = previous + left
        }
    }

    fun unmuted(
        helper: HelperCore,
        packageName: String,
    ) {
        synchronized(lock) {
            if (helper.isSameHelper(owner)) state.value = state.value - packageName
        }
    }

    fun clearUnless(helper: HelperCore) {
        synchronized(lock) {
            if (!helper.isSameHelper(owner)) {
                owner = null
                state.value = emptySet()
            }
        }
    }
}
