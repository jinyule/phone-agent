package dev.phoneagent.app.server

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.protocol.ClientTasks
import dev.phoneagent.core.protocol.Implementation
import dev.phoneagent.core.protocol.McpAudit
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.protocol.TaskTools
import dev.phoneagent.core.protocol.http.TokenVerifier
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.protocol.http.ToolServerEvents
import dev.phoneagent.core.storage.FileStoragePort
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress

/**
 * The process's MCP server, run by the settings and the pairing in [store] for as long as [serve]
 * runs (in its foreground service, [ToolServerService]):
 * - it listens while the settings are on and valid and a computer is paired, on their port;
 * - a change of the port, of screenshots or of the pairing starts it anew: every connection is
 *   dropped and the computer's tool task ends as a shutdown; [state] is [ServerState.Starting]
 *   until it listens again. The confirmation setting needs no restart: each computer's task reads
 *   it as it opens ([AppClientLauncher]), each `task_run` as it comes;
 * - a task the computer started with `task_run` is kept across a start anew for the same pairing
 *   (only the port or the screenshots changed, [restartFor]): it goes on, and the computer finds it
 *   by its id on the next start ([SharedTaskSlot.serve]). Anything else stops it when it still
 *   works and no computer finds it again: another pairing (so pairing another computer, or the same
 *   token again, stops the task the first one started), an unpairing, the setting turned off (also
 *   when on again by the next start), the service gone. So does a start anew that does not take it
 *   up: the store saved again meanwhile with any of those, or the new port taken; that stop is
 *   waited for, as a closing's, before the next start listens, the port taken is told, or the
 *   server is off or gone. Should the slot fail to let a kept task go (twice: in the loop, then
 *   as [serve] ends; once when the service goes, as it ends), it is given up: the closing is over,
 *   and the task stays in the slot, so the next start for the same computer takes it up as if kept
 *   for it, and one for any other lets it go, its stop waited for, before it listens;
 * - the old pairing's token is refused from the moment a new pairing, an unpairing or the setting
 *   turned off is saved, before the server is closed or started anew ([verifierFor]); turned on
 *   again, it is taken by the next start alone;
 * - each start has its own audit in `filesDir` (the one before is closed first, so there is one
 *   at a time), its own tasks and its own server. Its tasks are served to the slot before it
 *   listens, so no call comes before;
 * - the user's pause of the computer ([pause]) outlives a start anew, whatever starts it anew: a
 *   start begins paused when the user paused the start before, also while it closed or its port
 *   was taken, and did not allow the computer again since ([allow]). Kept in memory only: the
 *   process gone, the next start is not paused;
 * - closing a start: [state] says at once what the store asks for now ([ServerState.Starting]
 *   only to start anew). The tasks are closed before the server, so the calls queued are answered
 *   while the audit is open, and the calls its connections give up as they drop are a shutdown's.
 *   Then it waits, up to [SHUTDOWN_MS] in all, for the connections and the tool task to end, then
 *   stops serving the slot and, in the same time, for the stop that asks of a task the computer
 *   started ([SharedTaskSlot.serve]) unless it is kept; only then does it close the audit, and the
 *   next start comes after. A task that does not end in time is left behind: nothing queued in it
 *   runs, and until its run has stopped the slot is not taken by a computer's task and a command
 *   on the phone waits for it. Should closing fail (the server's close throwing, say), the slot is
 *   still let go, the audit closed and the start's work ended before the failure goes on. A
 *   closing holds a wake lock of its own, for [SHUTDOWN_MS] at most, let go once it is over: when
 *   the service goes away, its own lock goes with it, and the stops are still waited for in the
 *   background. A closing that kept a task is over only once a start took the task up or it was
 *   let go and its stop waited for: till then it is told as closing, holds that lock and tells
 *   the store's state no further, so the server is not told off before that stop.
 * - once a start has closed, and once a task kept for a start that does not come was let go, the
 *   store is read afresh: what is started and told next is what it says then, whatever was saved
 *   meanwhile.
 *
 * The computer's tasks share the phone's task slot with [slot]: they take it through the launcher,
 * and are [served][SharedTaskSlot.serve] while the server listens. The same server answers the
 * task-level tools, listed after the phone's tools, from the tasks in that slot ([AppPhoneTasks]):
 * `task_run` starts one there, unattended when the computer asks for it or the confirmation
 * setting says to refuse.
 *
 * [state] says what the server does; [counts] how many connections it turned away (503) or dropped
 * unanswered, and how many accepts failed, since the process started.
 */
internal class ToolServerHub(
    private val context: Context,
    val store: ToolServerStore,
    private val slot: SharedTaskSlot,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val parts: ServerParts = ServerParts(),
) {
    private val shown = MutableStateFlow<ServerState>(ServerState.Starting)
    private val closing = MutableStateFlow(false)
    private val serveLock = Mutex()
    private val counted = MutableStateFlow(ServerCounts())

    /** Held while a start closes, so the closing (the stops it waits for) is not put to sleep. */
    private val awake = parts.closingAwake(context)

    /** The slot handed from each start to the next, with a task kept for it. */
    private val handover = Handover(slot, main, awake, closing)

    /** The computer's tasks of the latest start, which the user's pause goes to and outlives. */
    private val latest = LatestTasks()

    @Volatile
    private var bound: Int? = null

    /** What the store asked of the server when [serve] last took it up; `null` while it does not run. */
    @Volatile
    private var acting: ServerPlan? = null

    /** What the server does. */
    val state: StateFlow<ServerState> = shown.asStateFlow()

    /**
     * Whether [serve] runs: the server's service is up and runs the server by the settings, also
     * while it reads them and while it starts the server anew ([ServerState.Starting]).
     */
    val serving: Boolean get() = serveLock.isLocked

    /**
     * What the server does as the shell and the Computer page are told it while [loaded] is the
     * store's state: [state] once [serve] has taken [loaded] up; else, and while [serve] does not
     * run, what [loaded] says, as with no server ([unservedState]). So a pairing, an unpairing or a
     * setting saved is told at once, not the server that is about to close, and no service is not
     * told as starting.
     */
    fun stateFor(loaded: ToolServerState): ServerState =
        if (planOf(loaded) == acting) shown.value else unservedState(loaded)

    /**
     * Whether a start of the server is closing: from its close until its task has ended (or was
     * left behind), the slot let go and its audit closed; when that closing kept a task for the
     * next start, until a start took it up or it was let go, its stop waited for. The service stays
     * until then.
     */
    val settling: StateFlow<Boolean> = closing.asStateFlow()

    /** The connections not served and the accepts that failed, since the process started. */
    val counts: StateFlow<ServerCounts> = counted.asStateFlow()

    /** Told of the connections the server did not serve and the accepts that failed; counts them. */
    internal val events: ToolServerEvents =
        ToolServerEvents(
            acceptFailed = { name ->
                Log.w(TAG, "accept failed ($name)")
                counted.update { it.copy(acceptFailed = it.acceptFailed + 1) }
            },
            turnedAway = { counted.update { it.copy(turnedAway = it.turnedAway + 1) } },
            dropped = { counted.update { it.copy(dropped = it.dropped + 1) } },
        )

    /**
     * The port the server listens on, none while it does not: the app's own, which the search for
     * adbd skips ([dev.phoneagent.app.adb.loopbackScan]).
     */
    fun ownPorts(): Set<Int> = bound?.let(::setOf).orEmpty()

    /**
     * The user on the phone allows the computer's calls again, after pausing them: also while a
     * start closes or the port is taken, so the next start is not paused.
     */
    fun allow() {
        latest.allow()
    }

    /**
     * The user on the phone pauses the computer's calls ([ClientTasks.pause]) until allowing them
     * again. The pause outlives a start of the server anew: asked for while the server listens,
     * while a start closes or while its port is taken, the next start begins paused too
     * ([LatestTasks.next]). Nothing before the first start. The pause is asked for, as the phone's
     * task slot reads it ([ServerTasks.pauseRequests]), before this first suspends, and before a
     * start that comes meanwhile takes the pause over.
     */
    suspend fun pause() {
        latest.pause()
    }

    /** Saves the settings [change] makes of the stored ones ([ToolServerStore.update]), on the IO dispatcher. */
    suspend fun update(change: (ToolServerSettings) -> ToolServerSettings): Unit =
        withContext(io) { store.update(change) }

    /** Pairs a new token made on the phone ([ToolServerStore.newToken]) on the IO dispatcher, and returns it. */
    suspend fun newToken(): String = withContext(io) { store.newToken() }

    /** Forgets the paired computer ([ToolServerStore.unpair]), on the IO dispatcher. */
    suspend fun unpair(): Unit = withContext(io) { store.unpair() }

    /** Whether the server's setting is on; reads [store] first if it was not. */
    suspend fun settingOn(): Boolean = (store.stateLoaded(io) as? ToolServerState.Loaded)?.settings?.enabled == true

    /**
     * Runs the server by [store] until cancelled, and closes it then. Reads the store first if it
     * was not. One at a time: a second call waits until the first has closed its server. Called on
     * any dispatcher: the slot is told on [main] alone, and what it is told, and the stop that asks
     * for, is not given up when this is cancelled meanwhile.
     */
    suspend fun serve() {
        serveLock.withLock {
            inTurn(
                {
                    store.stateLoaded(io)
                    while (true) {
                        // Read afresh each time round, once the start before has closed: a plan is
                        // taken up and told only as the store says it, and the wait below is for a
                        // store that differs from it, whatever was saved meanwhile. One read decides
                        // whether a task kept for the next start is let go: a store asking for no
                        // server lets it go and waits for its stop, then is read again; one asking
                        // to listen keeps it for that start, which lets it go itself should the
                        // store ask for another before it takes it up ([ServerPlan.Listen.computerIn]).
                        var read = planOf(store.state.value)
                        if (read is ServerPlan.Idle) {
                            handover.letGoKept()
                            read = planOf(store.state.value)
                        }
                        val plan = read
                        acting = plan
                        when (plan) {
                            is ServerPlan.Idle -> {
                                shown.value = plan.state
                                store.state.first { planOf(it) != plan }
                            }

                            is ServerPlan.Listen -> {
                                coroutineScope {
                                    val listening = launch(start = CoroutineStart.UNDISPATCHED) { listen(plan) }
                                    store.state.first { planOf(it) != plan }
                                    listening.cancelAndJoin()
                                }
                            }
                        }
                    }
                },
                // A task kept for a start that does not come, its service gone, is stopped too; let
                // go once more when the slot failed to let it go in the loop.
                { handover.letGoKept() },
                // Also when the slot failed to let it go here: that closing is over all the same,
                // the task given up to the slot ([Handover.giveUp]).
                {
                    handover.giveUp()
                    acting = null
                    shown.value = ServerState.Starting
                },
            )
        }
    }

    /** Listens as [plan] says until cancelled, then closes the server, the tasks and the audit. */
    private suspend fun listen(plan: ServerPlan.Listen) {
        val settings = plan.settings
        val work = CoroutineScope(SupervisorJob() + io + FAILURES)
        val audit = McpAudit(FileStoragePort(context.filesDir.toPath(), io))
        val unattended = { unattendedIn(store.state.value) }
        val launcher = AppClientLauncher(context, settings.client(), slot, unattended)
        val served =
            latest.next { paused ->
                ClientTasks(parts.launcher(launcher), work, audit, settings.client(), pausedAtStart = paused)
            }
        val running = served.tasks
        val assembly = launcher.assembly
        val listed = assembly.listed + TaskTools.listed(settings.client())
        val dispatcher = McpDispatcher(listed, assembly.instructions, implementation(context))
        val tokens = verifierFor(store, plan)
        val phoneTasks = AppPhoneTasks(slot, unattended)
        val server =
            ToolServer(settings.server(), tokens, dispatcher, running, events = events, phoneTasks = phoneTasks)
        try {
            // A task kept for another computer is stopped before this one's server listens; so is
            // one kept for this, should the store ask for another meanwhile.
            handover.serve(served) { plan.computerIn(store.state.value) }
            val address = parts.bound(server, work, io)
            if (address == null) {
                // No server for the computer to find a task kept for it: stopped.
                handover.serve(null)
                shown.value = ServerState.PortTaken(settings.port)
                awaitCancellation()
            }
            bound = address.port
            running.paused.collect { paused -> shown.value = ServerState.Listening(address.port, paused) }
        } finally {
            withContext(NonCancellable) {
                // First, on this thread: a task_run under way opens no task for the server, and one
                // that opens gets no command, while the connections and the tasks are waited for.
                slot.closing()
                // Also when the server's service went away meanwhile, which let go of its own lock.
                awake.hold(SHUTDOWN_MS)
                closing.value = true
                // No longer this plan's server: a store saved meanwhile is told as with no server,
                // also the plan just closed saved again.
                acting = null
                shown.value = unservedState(store.state.value)
                bound = null
                var unserved = false
                inTurn(
                    {
                        running.close()
                        parts.close(server)
                        val ended =
                            withTimeoutOrNull(SHUTDOWN_MS) {
                                parts.closed(server)
                                running.awaitClosed()
                                val stopping = handover.closed(restartFor(plan, store.state.value))
                                unserved = true
                                stopping?.join()
                            }
                        if (ended == null) Log.w(TAG, "the tasks did not end within $SHUTDOWN_MS ms; left behind")
                    },
                    // Also when closing failed: the slot is told, the audit closed and the work
                    // ended before the failure goes on.
                    { released(unserved, audit, work) },
                )
            }
        }
    }

    /**
     * The last of a start's closing, each step also when one before failed ([inTurn]): the slot
     * told, unless [unserved] says it was (cut short before: told now, its stops not waited for);
     * then [audit] closed, [work] cancelled, and the closing over, its wake lock let go, and the
     * store's state told, unless a task was kept for the next start ([Handover.kept]): the closing
     * goes on until a start takes it up or it is let go.
     */
    private suspend fun released(
        unserved: Boolean,
        audit: McpAudit,
        work: CoroutineScope,
    ): Unit =
        inTurn(
            { if (!unserved) withContext(main) { slot.serve(null) } },
            { audit.close() },
            {
                work.cancel()
                if (!handover.kept) {
                    shown.value = unservedState(store.state.value)
                    closing.value = false
                    awake.release()
                }
            },
        )

    companion object {
        @Volatile
        private var instance: Pair<Context, ToolServerHub>? = null

        /** The process-wide hub (one per application object, so tests get fresh ones). */
        fun of(context: Context): ToolServerHub {
            val app = context.applicationContext
            return instance?.takeIf { it.first === app }?.second
                ?: synchronized(this) {
                    instance?.takeIf { it.first === app }?.second
                        ?: ToolServerHub(
                            app,
                            ToolServerStore(lazy { app.filesDir }, lazy { app.noBackupFilesDir }),
                            Tasks.of(app),
                        ).also { instance = app to it }
                }
        }

        /** Makes [hub] the hub of [context]'s application. */
        @VisibleForTesting
        fun install(
            context: Context,
            hub: ToolServerHub,
        ) {
            synchronized(this) { instance = context.applicationContext to hub }
        }
    }
}

/** What the MCP server does. */
internal sealed interface ServerState {
    /**
     * Not listening yet: its service is not running ([ToolServerHub.serving] is `false`), or it
     * reads the settings, or it starts the server anew.
     */
    data object Starting : ServerState

    /** The setting is off. */
    data object Off : ServerState

    /** Its settings cannot be read; they are to be saved again. */
    data object SettingsBroken : ServerState

    /** No computer is paired, so it does not listen. */
    data object Unpaired : ServerState

    /**
     * It listens on 127.0.0.1:[port].
     *
     * @property paused whether the user paused the computer's calls.
     */
    data class Listening(
        val port: Int,
        val paused: Boolean,
    ) : ServerState

    /** It cannot listen on [port]: another app has it. */
    data class PortTaken(
        val port: Int,
    ) : ServerState
}

/**
 * Connections the server did not serve, and accepts that failed.
 *
 * @property turnedAway connections past the limit, answered 503.
 * @property dropped connections past those, closed unanswered.
 * @property acceptFailed accepts that failed while the server listened.
 */
internal data class ServerCounts(
    val turnedAway: Long = 0,
    val dropped: Long = 0,
    val acceptFailed: Long = 0,
)

/** What the settings ask of the server. */
internal sealed interface ServerPlan {
    /** Not to listen, for the reason [state] tells. */
    data class Idle(
        val state: ServerState,
    ) : ServerPlan

    /**
     * To listen for [pairing] with [settings]: the saved port and screenshots, the rest the
     * defaults. The confirmation setting is read as each task opens, so a change of it alone
     * leaves a listening server as it is. [switchOffs] is the store's count of the setting turned
     * off ([ToolServerState.Loaded.switchOffs]), so turned off and on again it is another plan.
     */
    data class Listen(
        val settings: ToolServerSettings,
        val pairing: Pairing.Paired,
        val switchOffs: Long = 0,
    ) : ServerPlan {
        /**
         * The computer it listens for, as the task slot is told it ([SharedTaskSlot.serve]):
         * [pairing], with the setting not turned off since ([switchOffs]); equal for plans that
         * differ only in their port or screenshots.
         */
        val computer: Any get() = pairing to switchOffs

        /**
         * The computer a start for this plan serves its tasks for ([SharedTaskSlot.serve]),
         * taking up a task kept for it: [computer] while the store's state [now] still asks to
         * listen for it; `null` once it asks for anything else, so a task kept is let go.
         */
        fun computerIn(now: ToolServerState): Any? = computer.takeIf { it == (planOf(now) as? Listen)?.computer }
    }
}

/**
 * The server's state while nothing serves it: what [state]'s settings and pairing say, and
 * [ServerState.Starting] when they say it would listen.
 */
internal fun unservedState(state: ToolServerState): ServerState =
    when (val plan = planOf(state)) {
        is ServerPlan.Idle -> plan.state
        is ServerPlan.Listen -> ServerState.Starting
    }

/** What [state]'s settings and pairing ask of the server. */
internal fun planOf(state: ToolServerState): ServerPlan {
    val loaded = state as? ToolServerState.Loaded
    val settings = loaded?.settings
    val paired = loaded?.pairing as? Pairing.Paired
    return when {
        loaded == null -> ServerPlan.Idle(ServerState.Starting)
        settings == null -> ServerPlan.Idle(ServerState.SettingsBroken)
        !settings.enabled -> ServerPlan.Idle(ServerState.Off)
        paired == null -> ServerPlan.Idle(ServerState.Unpaired)
        else -> ServerPlan.Listen(settings.listened(), paired, loaded.switchOffs)
    }
}

/** What of these settings a server listens with ([ServerPlan.Listen.settings]): the port and screenshots. */
private fun ToolServerSettings.listened() = ToolServerSettings(port = port, screenshots = screenshots)

/**
 * The computer [plan] is for ([ServerPlan.Listen.computer]), when the store's state [now] asks to
 * start anew for it: the same pairing, the setting not turned off meanwhile (also when on again),
 * only the port or the screenshots changed. A task that computer started is then kept for the next
 * start ([SharedTaskSlot.serve]); `null` keeps nothing.
 */
internal fun restartFor(
    plan: ServerPlan.Listen,
    now: ToolServerState,
): Any? {
    val next = planOf(now)
    return plan.computer.takeIf { next != plan && next is ServerPlan.Listen && next.computer == it }
}

/**
 * The computer's tasks of the latest start, also while it closes and once it closed, until the
 * next start takes their place ([next]): the user's [pause] and [allow] go to them, so the next
 * start begins paused as they are. None before the first start.
 */
private class LatestTasks {
    private val lock = Any()

    @Volatile
    private var tasks: ServerTasks? = null

    /** Allows the latest tasks' calls again ([ServerTasks.allow]); nothing before the first start. */
    fun allow() {
        synchronized(lock) { tasks?.allow() }
    }

    /**
     * Pauses the latest tasks ([ClientTasks.pause]): asked for before this first suspends, and
     * before a start that comes meanwhile reads it ([next]). Nothing before the first start.
     */
    suspend fun pause(): Unit =
        coroutineScope {
            // Undispatched under the lock: the pause is counted before the next start reads it.
            synchronized(lock) { tasks?.let { launch(start = CoroutineStart.UNDISPATCHED) { it.pause() } } }
        }

    /**
     * A start's tasks, which [build] makes paused at the start when asked: when the user paused
     * the latest tasks ([ServerTasks.paused], a pause still asked for included) and has not
     * allowed them since. They take the place of those in the same step, so a pause or an allow
     * comes either before, and counts for these, or after, and goes to these.
     */
    fun next(build: (pausedAtStart: Boolean) -> ClientTasks): ServerTasks =
        synchronized(lock) { ServerTasks(build(tasks?.paused == true)).also { tasks = it } }
}

/**
 * Hands the task slot from a start of the server to the next ([SharedTaskSlot.serve]), on [main],
 * whatever cancels the caller meanwhile: what the slot is told is not lost, and a stop it asks
 * for is waited for, up to [SHUTDOWN_MS], told as closing ([closing] `true`) and held awake by
 * [awake] meanwhile. A closing that keeps a task for the next start leaves both so ([kept]) until a
 * start takes the task up or it is let go.
 */
private class Handover(
    private val slot: SharedTaskSlot,
    private val main: CoroutineDispatcher,
    private val awake: KeepAwake,
    private val closing: MutableStateFlow<Boolean>,
) {
    /**
     * Whether the closing before kept a task for the next start ([closed]) that no start took up
     * and nothing let go since: that closing is not over. Read and written by one caller at a time.
     */
    var kept = false
        private set

    /**
     * A start's closing, once its connections and tasks ended (told and held awake already): the
     * slot serves no tasks, a task the computer started kept for [restart] unless it is `null`
     * ([restartFor]). Returns the stop to wait for; `null` for none, a task kept say.
     */
    suspend fun closed(restart: Any?): Job? {
        val stopping = withContext(main) { slot.serve(null, restart) }
        kept = restart != null && stopping == null
        return stopping
    }

    /** Lets go of a task kept for a start that does not come ([kept]), and waits for its stop. */
    suspend fun letGoKept() {
        if (kept) serve(null)
    }

    /**
     * Serves the slot [tasks] for the computer [computer] gives, read on [main] (none by default),
     * and waits for the stop that asks for: a task kept for another computer, or by a closing
     * when [tasks] is `null`. A closing that [kept] a task is over once the next start took it up,
     * or once it was let go and its stop recorded (or waited for in vain). Should the slot fail,
     * it was not told: a closing that kept a task goes on, for the caller to let it go again or
     * [giveUp].
     */
    suspend fun serve(
        tasks: ExternalTasks?,
        computer: () -> Any? = { null },
    ): Unit =
        withContext(NonCancellable) {
            val held = kept
            val stopping = withContext(main) { slot.serve(tasks, computer()) }
            kept = false
            if (held || stopping != null) settle(stopping)
        }

    /**
     * Gives up a task kept for a start that does not come, the slot failing to let it go: the
     * closing kept for it is over, its wake lock let go. The slot keeps the task, still for the
     * computer it was kept for, until it is next told: a later start for that computer takes it up
     * ([SharedTaskSlot.serve]) with nothing stopped; a start for another (another pairing, or the
     * setting turned off meanwhile) lets it go and waits for its stop before it listens. Nothing
     * when none is kept.
     */
    fun giveUp() {
        if (!kept) return
        kept = false
        closing.value = false
        awake.release()
    }

    /** Waits for [stopping], when there is one, as a closing; the closing over then. */
    private suspend fun settle(stopping: Job?) {
        awake.hold(SHUTDOWN_MS)
        closing.value = true
        try {
            if (stopping != null && withTimeoutOrNull(SHUTDOWN_MS) { stopping.join() } == null) {
                Log.w(TAG, "the kept task did not stop within $SHUTDOWN_MS ms; left behind")
            }
        } finally {
            closing.value = false
            awake.release()
        }
    }
}

/**
 * Runs [steps] in turn, each also when one before failed; then throws the first failure, with the
 * later ones added to it ([Throwable.addSuppressed]), so a cleanup that fails too does not hide why
 * the closing failed.
 */
@Suppress(
    "TooGenericExceptionCaught", // Each failure is kept, and the first thrown once all steps ran.
    "SuspendFunSwallowedCancellation", // Rethrown too, after the later steps: they run NonCancellable.
)
private suspend fun inTurn(vararg steps: suspend () -> Unit) {
    var first: Throwable? = null
    for (step in steps) {
        try {
            step()
        } catch (failure: Throwable) {
            val earlier = first
            if (earlier == null) {
                first = failure
            } else if (failure !== earlier) {
                earlier.addSuppressed(failure)
            }
        }
    }
    first?.let { throw it }
}

/** [server] listening in [scope], on [io], or `null` when its port cannot be bound (taken, most likely). */
private suspend fun ServerParts.bound(
    server: ToolServer,
    scope: CoroutineScope,
    io: CoroutineDispatcher,
): InetSocketAddress? =
    try {
        withContext(io) { listen(server, scope) }
    } catch (taken: IOException) {
        // Shown as the port taken; only the class is logged.
        Log.w(TAG, "cannot listen (${taken.javaClass.name})")
        null
    }

/** The store's state, read on [io] first if it was not. */
private suspend fun ToolServerStore.stateLoaded(io: CoroutineDispatcher): ToolServerState =
    state.value.takeUnless { it == ToolServerState.Loading } ?: withContext(io) { load() }

/** This app as the server names itself to a computer: its name and version. */
private fun implementation(context: Context): Implementation {
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
    return Implementation(SERVER_NAME, version.orEmpty())
}

/**
 * The tokens a start for [plan] takes: its pairing's, and only while [store] still asks to listen
 * for the same computer ([ServerPlan.Listen.computerIn]): that pairing, the setting on and not
 * turned off since, also when on again. A revocation, a new pairing or the setting turned off
 * takes effect on the next request once it is saved, before the server is closed or started anew;
 * a change of the port or of screenshots alone does not. A pairing is the one saved, not its
 * token: the same token paired again is a new pairing, served only by the start made for it, so
 * no call lands on a start about to close.
 */
internal fun verifierFor(
    store: ToolServerStore,
    plan: ServerPlan.Listen,
): TokenVerifier {
    val digest = plan.pairing.verifier()
    return TokenVerifier { token -> digest.verify(token) && plan.computerIn(store.state.value) != null }
}

/**
 * Whether a computer's task opening in [state] refuses what needs confirming on the phone: as the
 * settings say, and refusing while they are not loaded or cannot be read.
 */
internal fun unattendedIn(state: ToolServerState): Boolean =
    (state as? ToolServerState.Loaded)?.settings?.unattended ?: true

private const val TAG = "PhoneAgentServer"
private const val SERVER_NAME = "PhoneAgent"

/**
 * How long, in all, a closing start waits for its connections and the computer's tool task to end,
 * and for the stop of a task the computer started with `task_run` to be recorded.
 */
internal const val SHUTDOWN_MS = 10_000L

/** A connection or a run that failed past its own handling: logged by class only (a message may quote a screen). */
private val FAILURES =
    CoroutineExceptionHandler {
        _,
        failure,
        ->
        Log.w(TAG, "server work failed (${failure.javaClass.name})")
    }
