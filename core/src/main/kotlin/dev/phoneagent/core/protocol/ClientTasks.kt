package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.AgentSetup
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.SessionFollower
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** Builds the task the client's calls run in (D8): the app's assembly, or a test harness. */
public interface ClientLauncher {
    /**
     * A new task driven by [model]: its setup, whose `plan.model` is [model], whose system blocks
     * are the MCP instructions (`McpInstructions.blocks`) and whose tools are the phone tools,
     * those `tools/list` lists but the [TaskTools] (which are no tools of a task), with the screen
     * presenter built for `model.info.capabilities.vision`, [ClientConfig.loopConfig] and
     * the default interceptors only (anything that adds to the model view would show the log
     * something the client never saw); a new session id; and the start settings: the app's
     * security level, unattended when the server refuses what needs confirming (D9).
     *
     * `null` when the phone's one task slot is taken by a task of its own, or the phone does not let
     * the computer take it (a pause asked for): nothing is opened, and the call is answered
     * [ClientTexts.busy], or [ClientTexts.paused] once a pause was asked for ([ClientTasks.pause]).
     * Must answer at once, never wait for the slot: it is called under the tasks' lock, which the
     * phone takes to [pause][ClientTasks.pause] them.
     */
    public suspend fun launch(model: ChatModel): ClientLaunch?

    /**
     * The task [launch] built did not open: starting its loop failed, or the call opening it was
     * cancelled meanwhile. Gives back what [launch] took (the phone's task slot); nothing of the
     * task runs. Called once for such a task, under the tasks' lock like [launch], so it must not
     * wait for the slot either; it may let go of it after returning.
     */
    public fun withdraw(launch: ClientLaunch)
}

/**
 * A task [ClientLauncher.launch] built.
 *
 * @property setup what the loop runs with.
 * @property sessionId the new session.
 * @property settings record 1 of its log.
 */
public data class ClientLaunch(
    val setup: AgentSetup,
    val sessionId: SessionId,
    val settings: TaskStarted,
)

/** How a client's call ends. */
public sealed interface ClientAnswer {
    /**
     * A result for the client: the call's `tool/result` as its model view, or a fixed refusal
     * ([ClientTexts]) for a call the phone did not run.
     *
     * @property result the result.
     */
    public data class Result(
        val result: CallToolResult,
    ) : ClientAnswer

    /**
     * No result can be given (the log is unreadable or lacks it): a JSON-RPC error.
     *
     * @property error the error.
     */
    public data class Failed(
        val error: JsonRpcError,
    ) : ClientAnswer

    /**
     * The client gave the call up ([ClientCall.cancel]): it gets no answer, its stream just ends
     * (a cancelled request SHOULD get no response, 2025-11-25 cancellation).
     */
    public data object GivenUp : ClientAnswer
}

/** One `tools/call` from [ClientTasks.submit] until it is answered. */
public interface ClientCall {
    /**
     * What the phone waits for while this call runs: the user (a confirmation, a question), a
     * handoff, or the lock screen; `null` while it waits in the queue, runs, or is answered.
     */
    public val waitingFor: WaitReason?

    /**
     * Suspends until the call is answered. Cancelling the caller only stops the wait. A call that
     * ran gives its result once: asked again, it is answered with an internal error, never with
     * another call's result. An answer cancelled while it reads the result's images has used the
     * result up: asked again, the call is answered with an internal error too (one cancelled while
     * it reads the log has not). The server asks each call once.
     */
    public suspend fun answer(): ClientAnswer

    /**
     * The client gave the call up (it closed the stream or cancelled the request, D3): a queued
     * call leaves the queue untouched, a running one stops the task's run, so a pending
     * confirmation is withdrawn and the call is recorded CANCELLED; the next call resumes the task.
     * Either way [answer] is [ClientAnswer.GivenUp] from then on. Nothing happens once the call is
     * answered, so calling it again is harmless. Returns once the stop is requested, not done.
     */
    public suspend fun cancel()
}

/**
 * The tasks an MCP client's `tools/call`s run in (D6, D8, D10; design §3.2): at most one at a
 * time, opened at the first call, ended by idling, a step limit, a failed turn or a stop. Calls run
 * one by one in the order they were submitted, each as one step of the task's loop. All of it is
 * stateless towards the protocol: the task belongs to the server, not to a connection.
 *
 * - Opening: [ClientLauncher.launch], `task/start`, and the user message [ClientTexts.openedFor]
 *   with the client's name, so the first turn has the user input the loop needs. A task whose loop
 *   cannot start, or whose call is cancelled while it opens, is given back
 *   ([ClientLauncher.withdraw]); [opening] tells the phone an opening is under way.
 * - A call given up ([ClientCall.cancel]) is answered [ClientAnswer.GivenUp]: a queued one leaves
 *   the queue; a running one stops the run with [StopCause.USER], the task stays and the next call
 *   (or one queued meanwhile, as the run stops) resumes it ([AgentLoop.resume], then
 *   [ClientTexts.continued]); input queued on the stopped run is dropped, also when its stop was
 *   given up at the deadline. A stop given up at its deadline
 *   lets the next call resume the task at once, unless a write of the stopped run is still under
 *   way: then the log cannot be opened yet (`SessionBusyException`), the task ends, its queued
 *   calls are answered [ClientTexts.notRun], and the next call opens a new task. A resume that
 *   fails otherwise, or is cancelled, ends the task the same way, and what it threw goes on.
 *   `session/resumed` makes the policy forget the screen, so a screen action needs an observe first.
 * - Ending: the driver idling ([ClientConfig.idleMs]), a turn ending otherwise (its step limit, a
 *   tool ending it, a failure), or any other stop. Calls still queued then are answered
 *   [ClientTexts.notRun]. The next call opens a new task.
 * - The user on the phone stopping the computer's task goes through [pause] (D10): it ends the task
 *   and pauses the server, and calls are answered [ClientTexts.paused] until [allow]. A phone must
 *   not stop it straight on its run ([latest]) instead: a call given up stops the run with
 *   [StopCause.USER] too, the first stop wins, and when both come together the user's stop would
 *   be taken for the client's (the task kept, nothing paused). Such a stop pauses only when no call
 *   was given up just then. The calls queued at the pause are answered [ClientTexts.paused] at
 *   once. Allowed again before the paused run has stopped, the paused task is not resumed, nor is
 *   the pause taken back as the run stops: a call that comes meanwhile is answered
 *   [ClientTexts.notRun], and the first after the run has stopped opens a new task.
 *   A pause counts from the moment it is asked for, before it has the lock (another call may hold
 *   it): a call that gets the lock after that is answered [ClientTexts.paused], also one that was
 *   waiting for the lock before the pause was asked for. Nor is a call queued in the task handed
 *   to its loop from then on: the queue waits for the pause, which answers its calls
 *   [ClientTexts.paused]; [allow] withdraws the pauses still waiting for the lock that the
 *   user's stop asked for ([PauseSource.STOP]), not one a command on the phone asked for
 *   ([PauseSource.COMMAND]): the phone stops the task's run itself after that pause, which would
 *   pause the server anyway, so the pause goes through, and the server is paused again by it
 *   though it was allowed meanwhile. The call running
 *   as the pause is asked for goes on until the pause stops its run. Nor is a task kept for a
 *   call given up resumed from then on, also by its run's watcher that waited for the lock
 *   before the pause was asked for; a pause cancelled before it
 *   has the lock leaves the task stopped, its queued calls waiting for the computer's next call,
 *   which resumes it also when it is refused for a full queue. The computer ending such a task
 *   ([end]) answers them [ClientTexts.notRun].
 *   Only the call holding the lock as the pause is asked for goes on: queued in the open task, or
 *   opening one, unless the launcher gives none (answered [ClientTexts.paused] then, the launcher
 *   may see the pause too); queued, it does not run either, and the pause then ends that task as
 *   above. A pause cancelled before it has the lock refuses nothing more, and the queue goes on.
 * - Begun paused ([pausedAtStart]: the user paused the computer on the tasks of a server before,
 *   and has not allowed it since), the tasks are as paused from the first call on: every call is
 *   answered [ClientTexts.paused], `task_run` too, and no task opens until [allow].
 * - [close]: the calls queued are answered [ClientTexts.notRun] at once, and the task's run stops
 *   with [StopCause.SHUTDOWN]. A run stopped just before for a call given up keeps that cause (the
 *   first stop counts), but the task is not kept for it, nor is its stop a pause: nothing queued
 *   in it runs. [awaitClosed] returns once the task has ended.
 * - The computer ending its task ([end], `task_cancel` naming it): the run stops with
 *   [StopCause.USER] as for the user's stop, but the task ends for good and the server is not
 *   paused. Calls still queued are answered [ClientTexts.notRun]; the next call opens a new task.
 * - Opening while the phone's one task slot is taken by a task of its own (the launcher gives
 *   `null`): the call is answered [ClientTexts.busy] and nothing is opened; the next call tries
 *   again. Once open, the task holds the slot, so later calls never meet it taken.
 * - A stop given up at its deadline records no result for the call that was running: when that
 *   call was not the one given up (a [pause], [close]), it is answered with an internal error.
 * - A call answered [ClientTexts.queueFull], [ClientTexts.paused], [ClientTexts.notRun] or
 *   [ClientTexts.busy] gets the text only once its line is in the audit file of [audit]; when the
 *   line cannot be written it gets an internal error instead. The audit is the one of its storage,
 *   created and closed by the storage's owner and shared by every [ClientTasks] on it; [close]
 *   leaves it open.
 *
 * The loops and their watchers run in [scope]; [close] (and [awaitClosed]) before cancelling it, or
 * calls still waiting are answered only when their clients give up.
 */
@Suppress("TooManyFunctions") // One lock over the computer's task and its calls; each way in is its own step.
public class ClientTasks(
    private val launcher: ClientLauncher,
    private val scope: CoroutineScope,
    /** Where refusals are written before they are answered: its storage's one audit, not closed here. */
    internal val audit: McpAudit,
    /** The tasks' settings; the task-level tools' too ([ClientConfig.maxWaitMs]). */
    internal val config: ClientConfig = ClientConfig(),
    /** The fixed texts of the tasks and their calls; the server's progress messages too. */
    public val texts: ClientTexts = ClientTexts(),
    /**
     * Whether the tasks begin paused: the user paused the computer on tasks before these (a
     * server started anew), and has not allowed it since. Calls are refused as for a pause until
     * [allow]; no pause is counted for it ([pauseRequests]) and none is pending.
     */
    pausedAtStart: Boolean = false,
) {
    private val mutex = Mutex()

    /** The user's pause requests and whether the computer's calls are paused. */
    internal val pauses = PauseRequests(pausedAtStart)
    private val workingFlow = MutableStateFlow(false)
    private val latestRun = MutableStateFlow<TaskRuntime?>(null)
    private var current: ClientTask? = null

    /**
     * The current task until it ends, `null` once it did: set as a task opens and cleared as it
     * ends ([ClientTask.finish]), both under the lock; read without it as one reference ([openTask]).
     */
    private val opened = MutableStateFlow<ClientTask?>(null)
    private var closed = false

    @Volatile
    private var openingNow = false

    /** Calls that may wait behind the running one ([ClientConfig.queueLimit]). */
    internal val queueLimit: Int get() = config.queueLimit

    /** Whether the user on the phone paused the computer's calls. */
    public val paused: StateFlow<Boolean> = pauses.paused

    /**
     * How many pauses the user on the phone asked for ([pause]) so far: one counts as it is asked
     * for, before it waits for the lock, and stays counted when it is cancelled or the computer is
     * allowed again ([allow]). Read on any thread; changes together with [pausePending].
     */
    public val pauseRequests: Long get() = pauses.asked

    /**
     * Whether a pause asked for ([pause]) is pending: from before it waits for the lock until it
     * went through ([paused] then), was withdrawn by [allow] (only one of [PauseSource.STOP]), or
     * was cancelled. Read on any thread.
     */
    public val pausePending: Boolean get() = pauses.pending

    /**
     * Whether the computer's task has work: a call submitted and not answered yet, queued or
     * running (waiting on the phone's user included). `false` while the task waits for the
     * computer's next call, and with no task; a refused call is no work. The phone stays awake for
     * the task only while this is `true`.
     */
    public val working: StateFlow<Boolean> = workingFlow.asStateFlow()

    /**
     * The latest run of the computer's task, `null` before the first: what the phone shows, and
     * where the user answers its prompts. Stopping it is [pause].
     */
    public val latest: StateFlow<TaskRuntime?> = latestRun.asStateFlow()

    /**
     * Queues [call] in the current task, opening one when there is none. Answered at once when the
     * server is paused or closed, a pause was asked for and does not have the lock yet (also when
     * [call] waited for the lock before it was), the task was paused and its run has not stopped
     * yet, the queue is full, or a task would open while the phone's task slot is taken. Throws
     * what the launcher and `AgentLoop.start` or `resume` throw (the session could not be created
     * or reopened). A task whose resume threw has ended: the calls queued in it are answered
     * [ClientTexts.notRun], what the resume threw goes on to this caller (no handle is returned for
     * [call]), and the next call opens a new task.
     */
    public suspend fun submit(call: McpOutcome.Call): ClientCall =
        mutex.withLock {
            val task = live
            when {
                closed -> Refusal(this, call, RefusalText.NOT_RUN, task)
                paused.value || pauses.pending -> Refusal(this, call, RefusalText.PAUSED, task)
                task?.pausedByPhone == true -> Refusal(this, call, RefusalText.NOT_RUN, task)
                task == null -> open(call)
                else -> offer(task, call)
            }
        }

    /** The current task unless it ended. */
    private val live: ClientTask? get() = opened.value

    /**
     * The current task unless it ended: the one the computer's next call goes to, `null` when that
     * call opens a new task (none was opened, or the last one ended). Read without the tasks' lock,
     * so the task may end right after; never one that had ended when this was read.
     */
    public val openTask: TaskId? get() = opened.value?.taskId

    /**
     * Whether a task is being opened: from before the launcher is asked for it (so from before it
     * takes the phone's task slot) until it is open ([openTask]), or until its opening came to
     * nothing (the launcher gave none, or the task was [withdrawn][ClientLauncher.withdraw]). Set
     * and cleared under the tasks' lock, read without it: while it is `true`, the slot may be
     * this server's though no task of it is open yet.
     */
    public val opening: Boolean get() = openingNow

    /**
     * The user on the phone stopped the computer (D10): ends the task, its queued calls answered
     * [ClientTexts.paused] at once, and refuses calls until [allow]. The phone's only way to stop
     * the computer's task, also while a client gives a call up. Counts before it first suspends
     * (it waits for the lock): calls that get the lock from then on are refused, and the calls
     * queued in the task are not handed out, as described above. A pause cancelled before it has
     * the lock has no further effect, nor has one of [PauseSource.STOP] withdrawn by [allow]
     * before it has the lock: nothing is stopped then, and the server is not paused. One of
     * [PauseSource.COMMAND] is not withdrawn by [allow]: whoever asks for it stops the task's run
     * itself next, so it goes through and pauses the server, also after the user allowed the
     * computer again while it waited.
     */
    public suspend fun pause(source: PauseSource = PauseSource.STOP) {
        val request = pauses.ask(source)
        try {
            mutex.withLock {
                if (!pauses.begin(request)) return@withLock
                val task = live ?: return@withLock
                task.pausedByPhone = true
                for (left in task.driver.drain()) left.settle(Settled.Refused(RefusalText.PAUSED))
                if (task.stopped) task.finish() else task.runtime.stop(StopCause.USER)
            }
        } finally {
            pauses.done(request)
        }
    }

    /**
     * The computer ended its task [id] (`task_cancel`): ends it as described above, without pausing
     * the server, and returns once it ended, with the run it ended with: its last, which no run of
     * it follows. It returns once that run is where it ended, too ([Phase.Stopped], [Phase.Done] or
     * [Phase.Idle]): a task ends at its idle deadline while its run still records the end of its
     * turn; no time limit of its own. A task [id] that ended already is left as it is, its last run
     * returned too, while it is the latest task opened. `null`, and nothing happens, when no task
     * [id] was opened, or another one opened since.
     */
    public suspend fun end(id: TaskId): TaskRuntime? {
        val task =
            mutex.withLock {
                val task = current?.takeIf { it.taskId == id } ?: return@withLock null
                if (task !== live) return@withLock task
                task.ending = true
                if (task.stopped) {
                    // Kept stopped with calls queued (a pause held off its resume): nothing runs them now.
                    for (left in task.driver.close()) left.settle(Settled.Refused(RefusalText.NOT_RUN))
                    task.finish()
                } else {
                    task.runtime.stop(StopCause.USER)
                }
                task
            } ?: return null
        task.finished.await()
        val last = task.runtime
        last.phase.first { it.ended() }
        return last
    }

    /**
     * The user allows the computer's calls again and withdraws the pauses of [PauseSource.STOP]
     * waiting for the lock. A pause of [PauseSource.COMMAND] waiting for it stays pending
     * ([pausePending]) and pauses the server again as it goes through.
     */
    public fun allow() {
        pauses.allow()
    }

    /**
     * The server closes: later calls are refused (and audited: the audit stays open, its owner
     * closes it), the calls queued are answered [ClientTexts.notRun] at once, and the task's run
     * stops with [StopCause.SHUTDOWN]. The task is not resumed after.
     */
    public suspend fun close(): Unit =
        mutex.withLock {
            closed = true
            val task = current ?: return@withLock
            task.closedByServer = true
            for (left in task.driver.drain()) left.settle(Settled.Refused(RefusalText.NOT_RUN))
            if (task.stopped) task.finish()
            task.runtime.stop(StopCause.SHUTDOWN)
        }

    /**
     * Returns once the task [close] found has ended, at once when none was opened: its latest run
     * is [Phase.Stopped], its running call released, its queued calls answered, and [working] is
     * false. Called after [close]; no time limit of its own.
     */
    public suspend fun awaitClosed() {
        val (task, run) = mutex.withLock { current to latestRun.value }
        if (task != null) task.finished.await()
        if (run != null) run.phase.first { it is Phase.Stopped }
    }

    /**
     * [call] queued in [task], or refused because the queue is full; either way [task] is resumed
     * when it was kept stopped ([revive]), so the calls queued already go on.
     */
    private suspend fun offer(
        task: ClientTask,
        call: McpOutcome.Call,
    ): ClientCall {
        val queued = QueuedCall(call, task)
        val accepted = task.driver.offer(queued)
        revive(task)
        return if (accepted) queued else Refusal(this, call, RefusalText.QUEUE_FULL, task)
    }

    /**
     * A new task with [call] queued, its first turn opened; refused when the launcher gives none:
     * [ClientTexts.paused] once a pause was asked for meanwhile, else [ClientTexts.busy] (the phone's
     * task slot is taken). [opening] holds meanwhile; a task the launcher built that does not open
     * (its loop cannot start, or the call is cancelled) is withdrawn.
     */
    private suspend fun open(call: McpOutcome.Call): ClientCall {
        val driver = ClientDriver(config.vision, config.idleMs, texts.idleEnd, config.queueLimit, pauses, workingFlow)
        openingNow = true
        try {
            val launch =
                launcher.launch(driver)
                    ?: return Refusal(this, call, if (pauses.pending) RefusalText.PAUSED else RefusalText.BUSY, null)
            var published = false
            try {
                val runtime = AgentLoop.start(launch.setup, launch.sessionId, launch.settings, scope)
                val task = ClientTask(this, driver, launch, runtime, opened)
                current = task
                opened.value = task
                published = true
                val queued = QueuedCall(call, task)
                driver.offer(queued)
                watch(task, runtime)
                runtime.followup(input(texts.openedFor(call.client?.name)))
                return queued
            } finally {
                withdrawUnless(published, launch)
            }
        } finally {
            openingNow = false
        }
    }

    /** Gives [launch] back to the launcher unless its task was [published]. */
    private fun withdrawUnless(
        published: Boolean,
        launch: ClientLaunch,
    ) {
        if (!published) launcher.withdraw(launch)
    }

    /**
     * Resumes [task] when its run was stopped for a call given up; that stop came in this process,
     * so the input queued before it is dropped (`afterStop`). Ends the task instead, answering its
     * queued calls [ClientTexts.notRun], while a write of that run still holds the log, and when
     * the resume fails otherwise or is cancelled: then what it threw goes on to the caller. A task
     * so ended stays [ClientTask.stopped], as no run of it goes on. Nothing while a pause is
     * pending: the pause ends the task once it has the lock; cancelled before, the task stays
     * stopped, its queued calls waiting for the computer's next call to resume it.
     */
    private suspend fun revive(task: ClientTask) {
        if (!task.stopped || pauses.pending) return
        var resumed: TaskRuntime? = null
        try {
            resumed = resumedOrBusy(task)
        } finally {
            // Busy, failed or cancelled: no run goes on, so nothing is left for a call to wait on.
            if (resumed == null) {
                for (left in task.driver.close()) left.settle(Settled.Refused(RefusalText.NOT_RUN))
                task.finish()
            }
        }
        val runtime = resumed ?: return
        task.stopped = false
        task.runtime = runtime
        watch(task, runtime)
        runtime.followup(input(texts.continued))
    }

    /** [task]'s next run, or `null` while the run given up at its stop deadline still writes the log. */
    private suspend fun resumedOrBusy(task: ClientTask): TaskRuntime? =
        try {
            AgentLoop.resume(task.launch.setup, scope, afterStop = true)
        } catch (ignored: SessionBusyException) {
            // The run given up at its stop deadline still writes the log: the task cannot go on.
            null
        }

    /** Settles [task] once [runtime] stopped, its driver closed, or its turn ended under a running call. */
    private fun watch(
        task: ClientTask,
        runtime: TaskRuntime,
    ) {
        latestRun.value = runtime
        scope.launch {
            merge(task.driver.changes, runtime.phase).first { task.over(runtime.phase.value) }
            mutex.withLock { settle(task, runtime.phase.value) }
        }
    }

    /**
     * After [task]'s run ended in [phase]: releases its running call (its result is in the log).
     * A stop for a call given up keeps the task (resumed now when calls wait, unless a pause is
     * pending: [revive]), unless the computer is ending it; anything else ends it, a stop by the
     * user pausing the server, and answers the calls still queued.
     */
    private suspend fun settle(
        task: ClientTask,
        phase: Phase,
    ) {
        task.driver.release()
        val stopped = phase as? Phase.Stopped
        if (stopped != null && task.keptOnStop) {
            task.stopping = false
            task.stopped = true
            if (task.driver.hasQueued) revive(task)
            return
        }
        if (stopped?.cause == StopCause.USER && !task.endedFromOutside) pauses.markPaused()
        val text = if (paused.value) RefusalText.PAUSED else RefusalText.NOT_RUN
        for (left in task.driver.close()) left.settle(Settled.Refused(text))
        task.finish()
    }

    /**
     * [call]'s client gave it up: out of the queue, or, running, the run stops; either way it is
     * settled given up. Else (answered already) nothing.
     */
    internal suspend fun giveUp(call: QueuedCall): Unit =
        mutex.withLock {
            val task = call.task
            when {
                task.driver.withdraw(call) -> {
                    call.settle(Settled.GivenUp)
                }

                task.driver.running() === call -> {
                    call.settle(Settled.GivenUp)
                    task.stopping = true
                    task.runtime.stop(StopCause.USER)
                }
            }
        }
}

/** [text] for [call] in [task], once its line is in the audit file; an internal error when it cannot be. */
private suspend fun ClientTasks.refuse(
    call: McpOutcome.Call,
    text: RefusalText,
    task: ClientTask?,
): ClientAnswer = if (audit.refused(call, text, task?.taskId)) refused(text.of(texts)) else INTERNAL

/** How a queued call was settled. */
internal sealed interface Settled {
    /** It ran as tool call [id]; its result is in the log. */
    class Ran(
        val id: ToolCallId,
    ) : Settled

    /** It did not run: the client gets [text]. */
    class Refused(
        val text: RefusalText,
    ) : Settled

    /** Its client gave it up: it gets no answer (out of the queue, or its run stopped). */
    data object GivenUp : Settled
}

/** One task of [ClientTasks]: its driver, its launch, the runtime of its current run. */
internal class ClientTask(
    val owner: ClientTasks,
    val driver: ClientDriver,
    val launch: ClientLaunch,
    @Volatile var runtime: TaskRuntime,
    /** Its owner's open task, which it clears as it ends. */
    private val opened: MutableStateFlow<ClientTask?>,
) {
    /** Done once it is over ([finish]). */
    val finished = CompletableDeferred<Unit>()

    /** The computer is ending it ([ClientTasks.end]): its stop neither keeps it nor pauses the server. */
    var ending = false

    /** Its run is being stopped for a call given up. */
    var stopping = false

    /** Its server closed ([ClientTasks.close]): whatever stops its run, it is over then. */
    var closedByServer = false

    /** The user on the phone paused the computer ([ClientTasks.pause]): it is over once its run stops. */
    var pausedByPhone = false

    /**
     * Whether it ends whatever stops its run: the phone paused the computer, the server closed, or
     * the computer ends it.
     */
    val endedFromOutside: Boolean get() = pausedByPhone || closedByServer || ending

    /** Whether its run stopping is for a call given up, so it is kept for the next call. */
    val keptOnStop: Boolean get() = stopping && !endedFromOutside

    /**
     * Its run was stopped for a call given up; the next call resumes it. Cleared once a run
     * resumed; kept by a task that ended as its resume could not go on.
     */
    var stopped = false

    val taskId: TaskId get() = launch.setup.taskId

    /**
     * It is over: no more calls go to it (it is no longer its owner's open task), and whoever waits
     * for that ([finished]) goes on, maybe before the caller's next line (on another thread): called
     * once the calls queued in it were answered (its driver closed or drained).
     */
    fun finish() {
        opened.compareAndSet(this, null)
        finished.complete(Unit)
    }

    private val reading = Mutex()
    private val log = SessionFollower(launch.setup.files)
    private val results = mutableMapOf<ToolCallId, ToolResultRecorded>()

    /** Whether its current run ended for the tasks' purposes, in [phase]. */
    fun over(phase: Phase): Boolean =
        phase is Phase.Stopped ||
            driver.isClosed() ||
            (driver.running() != null && (phase == Phase.Idle || phase == Phase.Done))

    /**
     * The answer to the call that ran as [id]: its `tool/result` from the log, projected. Given
     * once: the result is let go, so asking for [id] again is answered with an internal error.
     */
    suspend fun resultOf(id: ToolCallId): ClientAnswer {
        val record = reading.withLock { results.remove(id) ?: readOn(id) }
        val result = record?.let { project(it) }
        return result?.let { ClientAnswer.Result(it) } ?: INTERNAL
    }

    /**
     * Reads the log on from where the last read stopped, keeping every `tool/result` read but
     * [id]'s until its call is answered (a call's answer may be asked after a later call's read
     * went past it): [id]'s, or `null` when the log cannot be read or lacks it.
     */
    private suspend fun readOn(id: ToolCallId): ToolResultRecorded? {
        val records =
            try {
                log.next()
            } catch (
                @Suppress("SwallowedException") unreadable: IOException,
            ) {
                // A log that cannot be read has no result to show; nothing else may stand in, its
                // message included (it may name files).
                emptyList()
            }
        for (record in records) {
            val recorded = record.event as? ToolResultRecorded ?: continue
            results[recorded.callId] = recorded
        }
        return results.remove(id)
    }

    private suspend fun project(record: ToolResultRecorded): CallToolResult? =
        try {
            CallToolResult.of(record, taskId) {
                launch.setup.files.blobs
                    .get(it)
            }
        } catch (
            @Suppress("SwallowedException") corrupted: IOException,
        ) {
            // A blob that no longer matches its hash is as missing as one that is gone.
            null
        }
}

/** A call queued in [task]. */
internal class QueuedCall(
    val request: McpOutcome.Call,
    val task: ClientTask,
) : ClientCall {
    /** The arguments as the tool call's raw JSON. */
    val args: String = request.arguments.toString()
    private val settled = CompletableDeferred<Settled>()

    override val waitingFor: WaitReason?
        get() = if (task.driver.running() === this) (task.runtime.phase.value as? Phase.Waiting)?.reason else null

    /** Answers this call [how]; the first settlement counts. */
    fun settle(how: Settled) {
        settled.complete(how)
    }

    override suspend fun answer(): ClientAnswer =
        when (val how = settled.await()) {
            is Settled.Ran -> task.resultOf(how.id)
            is Settled.Refused -> task.owner.refuse(request, how.text, task)
            Settled.GivenUp -> ClientAnswer.GivenUp
        }

    override suspend fun cancel() {
        task.owner.giveUp(this)
    }
}

/** [call] refused with [text] before it was queued, in [task] (`null`: none was open). */
private class Refusal(
    private val tasks: ClientTasks,
    private val call: McpOutcome.Call,
    private val text: RefusalText,
    private val task: ClientTask?,
) : ClientCall {
    override val waitingFor: WaitReason? get() = null

    override suspend fun answer(): ClientAnswer = tasks.refuse(call, text, task)

    override suspend fun cancel() {
        // Answered already: nothing ran, so there is nothing to give up.
    }
}

private fun refused(text: String): ClientAnswer =
    ClientAnswer.Result(CallToolResult(listOf(ContentBlock.Text(text)), isError = true, meta = JsonObject(emptyMap())))

private fun input(text: String): UserInput = UserInput(listOf(Part.Text(text)))

/** Whether a run is where it ended, as its task's last: stopped, or its turn ended and nothing else follows. */
private fun Phase.ended(): Boolean = this is Phase.Stopped || this == Phase.Done || this == Phase.Idle

private val INTERNAL = ClientAnswer.Failed(JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))
