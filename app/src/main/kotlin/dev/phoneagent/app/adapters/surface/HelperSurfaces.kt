package dev.phoneagent.app.adapters.surface

import android.util.Log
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
 * [capability] follows [source], watched on [scope]: before Android 14 it is API_TOO_OLD whatever
 * the helper; without a helper PRIVILEGE_NOT_READY; each helper connected anew is probed once
 * ([SurfaceProber]), Unknown meanwhile. Displays belong to the helper that made them: when it goes
 * or another one comes, they are gone with it; their frames are closed, their tasks sent on [lost],
 * every later call for them fails as unavailable, and [release] only forgets them.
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

    /** Pid of the helper [state] was probed with; `null` when [state] is not about a helper. */
    @Volatile
    private var probedPid: Int? = null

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

                helper == null || helper.pid != probedPid -> {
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

    override suspend fun takeBack(ticket: HandoffTicket): SurfaceRef =
        mutex.withLock {
            val display = held.live(ticket.task, source)
            val token = ticket.token.toIntOrNull()
            if (token == null || token != display.handed || ticket.from != display.ref) {
                throw ScreenUnavailableException("this handoff is not open: taken back already, or not this task's")
            }
            display.handed = null
            moves.bringBack(display, token)
            ticket.from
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
        mutex.withLock { goneUnless(helper?.pid) }
        when {
            device.sdk < MIN_SDK -> {
                val tooOld = "agent displays need Android 14 (API $MIN_SDK); this device runs API ${device.sdk}"
                publish(null, SurfaceCapability.Unavailable(SurfaceUnavailableReason.API_TOO_OLD, tooOld))
            }

            helper == null -> {
                publish(null, SurfaceCapability.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NO_HELPER))
            }

            helper.pid != probedPid -> {
                publish(null, SurfaceCapability.Unknown)
                publish(helper.pid, prober.probe(helper))
                Log.i(HeldDisplay.TAG, "helper ${helper.pid}: ${state.value}; ${prober.lastWindowCheck}")
            }
        }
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
        pid: Int?,
        capability: SurfaceCapability,
    ) {
        probedPid = pid
        state.value = capability
    }

    private companion object {
        /** Android 14: displays the helper makes are tracked by accessibility from then on (D2). */
        const val MIN_SDK = 34
        const val LOST_KEPT = 16
        const val NO_HELPER = "the privileged helper is not connected"
        val NOT_READY =
            SurfaceAllocation.Unavailable(
                SurfaceUnavailableReason.PRIVILEGE_NOT_READY,
                "the privileged helper changed or is not connected; it is probed again first",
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
