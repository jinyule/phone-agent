package dev.phoneagent.app.adapters.surface

import android.util.Log
import dev.phoneagent.app.adapters.screen.ScreenHost
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.HelperSource
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceManager
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * Displays belong to the helper that made them: when it goes or another one comes, they are gone
 * with it; their frames are closed, their tasks sent on [lost], every later call for them fails as
 * unavailable, and [release] only forgets them. A service that goes leaves them alone.
 *
 * Mutes (D13): each package [started] on a task's display is muted until [release]; a handoff
 * lifts them while the app is with the user ([TaskMoves]), and a package that shows on the main
 * display outside a handoff ([shownOnMain]) is unmuted and forgotten.
 *
 * Handoffs: one at a time across tasks (D12); a second one fails before anything moves.
 */
internal class HelperSurfaces(
    private val source: HelperSource,
    private val device: SurfaceDevice,
    scope: CoroutineScope,
    private val config: SurfaceConfig = SurfaceConfig(),
    io: CoroutineDispatcher = Dispatchers.IO,
) : SurfaceManager {
    private val state = MutableStateFlow<SurfaceCapability>(SurfaceCapability.Unknown)
    override val capability: StateFlow<SurfaceCapability> = state.asStateFlow()

    /** The helper and the service [state] was probed with; `null` when [state] is not a probe's result. */
    @Volatile
    private var probed: Probe? = null

    private val lostTasks =
        MutableSharedFlow<TaskId>(extraBufferCapacity = LOST_KEPT, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Tasks whose display went with its helper (app-internal, design §7: the run is ended). */
    val lost: Flow<TaskId> = lostTasks.asSharedFlow()

    private val prober = SurfaceProber(device, config)

    /**
     * What the last probe's window check saw: how many windows on the probe display, after how
     * long, or why it failed (also in logcat; [SurfaceCapability.Available] has no detail).
     */
    val lastWindowCheck: String? get() = prober.lastWindowCheck
    private val maker = DisplayMaker(device, config)
    private val moves = TaskMoves(io, config)

    /** Structural changes and moves; [held] is also read without it. */
    private val mutex = Mutex()
    private val held = ConcurrentHashMap<TaskId, HeldDisplay>()
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val limitReached = "the limit of ${config.maxDisplays} agent display(s) at once is reached"

    init {
        source.onChange { changes.trySend(Unit) }
        changes.trySend(Unit)
        scope.launch(io) { device.accessibility.collect { changes.trySend(Unit) } }
        scope.launch(io) { changes.consumeEach { follow() } }
    }

    override suspend fun agentDisplay(task: TaskId): SurfaceAllocation {
        val known = state.first { it != SurfaceCapability.Unknown }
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

                held.values.count { !it.gone } >= config.maxDisplays -> {
                    SurfaceAllocation.Unavailable(SurfaceUnavailableReason.CREATE_FAILED, limitReached)
                }

                else -> {
                    val (allocation, display) = withContext(NonCancellable) { maker.make(helper) }
                    if (display != null) held[task] = display
                    allocation
                }
            }
        }
    }

    override suspend fun release(task: TaskId) {
        mutex.withLock {
            val display = held.remove(task) ?: return@withLock
            val live = !display.gone && source.current()?.pid == display.helper.pid
            if (live) released(display.helper, display.displayId)
            display.frames.close()
            if (live) display.setAll(muted = false)
        }
        // A probe put off while this display was in use may be due now.
        changes.trySend(Unit)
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
            moves.handOut(display, task, kind)
        }
    }

    /**
     * Takes [ticket]'s app back ([TaskMoves.bringBack]); a caller already cancelled moves nothing
     * and keeps its ticket (a take-back cut off by the runtime goes through its own non-cancellable
     * call).
     */
    override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef {
        currentCoroutineContext().ensureActive()
        return mutex.withLock {
            val display = held.live(ticket.task, source)
            val token = ticket.token.toIntOrNull()
            if (token == null || token != display.handed || ticket.from != display.ref) {
                throw ScreenUnavailableException("this handoff is not open: taken back already, or not this task's")
            }
            display.handed = null
            moves.bringBack(display, token)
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
     * opened it there. Not during a handoff, whose take-back mutes the task's packages again.
     */
    fun shownOnMain(packageName: String) {
        held.values.filter { !it.gone && it.handed == null }.forEach { it.forget(packageName) }
    }

    /** [task]'s display, its helper and frames, for its screen port; `null` when it has none. */
    fun displayOf(task: TaskId): HeldDisplay? = held[task]?.takeIf { !it.gone }

    private suspend fun follow() {
        val helper = source.current()
        val host = device.accessibility.value
        val due =
            mutex.withLock {
                goneUnless(helper?.pid)
                dueProbe(helper, host)
            } ?: return
        publish(due, prober.probe(due.helper, due.host))
        Log.i(HeldDisplay.TAG, "helper ${due.helper.pid}: ${state.value}; ${prober.lastWindowCheck}")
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

    /** Marks the displays of every helper but [pid] gone. */
    private fun goneUnless(pid: Int?) {
        for ((task, display) in held) {
            if (display.gone || display.helper.pid == pid) continue
            display.gone = true
            display.frames.close()
            lostTasks.tryEmit(task)
        }
    }

    private fun publish(
        probe: Probe?,
        capability: SurfaceCapability,
    ) {
        probed = probe
        state.value = capability
    }

    /** A probe of [helper] with the service's connection [host]. */
    private class Probe(
        val helper: HelperCore,
        val host: ScreenHost,
    ) {
        /** Whether it was of [other]'s pid and of the very connection [connection]. */
        fun isFor(
            other: HelperCore,
            connection: ScreenHost?,
        ): Boolean = other.pid == helper.pid && connection === host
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

/** [task]'s display, while the helper that made it is the one connected. */
private fun Map<TaskId, HeldDisplay>.live(
    task: TaskId,
    source: HelperSource,
): HeldDisplay {
    val display = this[task] ?: throw ScreenUnavailableException("the task has no agent display")
    if (display.gone || source.current()?.pid != display.helper.pid) {
        throw ScreenUnavailableException("the helper that made the agent display is gone")
    }
    return display
}
