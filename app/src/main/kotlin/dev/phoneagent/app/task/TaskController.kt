package dev.phoneagent.app.task

import android.util.Log
import dev.phoneagent.core.agent.LoopEvent
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.TreeMap

/**
 * One task: the way to open the next run of it after a stop (phase1 §3.7: the task goes on in a
 * new runtime on the same log), and its log.
 */
internal interface TaskSession {
    /** Opens the next run of the task on its log, running in [scope]; it waits for the next command. */
    suspend fun resume(scope: CoroutineScope): TaskRuntime

    /** The task's log as written so far. Throws [IOException] when it cannot be read. */
    suspend fun log(): SessionLog

    /** The cards of the task's tools. */
    val cards: StepCards

    /** Where the task runs. */
    val plan: SurfacePlan

    /**
     * Gives back what the task holds (its agent display); called once, after its last run stopped,
     * when the task is forgotten. Returns once done, also when the caller is cancelled.
     */
    suspend fun close()

    /**
     * Sends once the task's agent display is lost; to a collector that comes later, at once while
     * it is gone. Never for a task on the main display.
     */
    val lost: Flow<Unit>
}

/** A started task: its session and the runtime of its first run. */
internal class StartedTask(
    val session: TaskSession,
    val runtime: TaskRuntime,
)

/**
 * Starts tasks. Throws [TaskUnavailableException] when no task can start for a reason the user can
 * act on, [IOException] when the session log cannot be created.
 */
internal fun interface TaskLauncher {
    /** Starts a new task whose runtime runs in [scope]. */
    suspend fun start(scope: CoroutineScope): StartedTask
}

/** No task can start, for [reason]. */
internal class TaskUnavailableException(
    val reason: TaskProblem,
) : Exception("task unavailable: $reason")

/** What kept a command from reaching a task, or ended its run. */
internal enum class TaskProblem {
    /** No main model is set up, or its settings cannot be used. */
    NO_MODEL,

    /** The main model's key must be entered again. */
    KEY_MISSING,

    /** The session log could not be created, opened or read. */
    STORAGE,

    /** Anything else; only its class was logged. */
    UNEXPECTED,

    /**
     * The task's agent display was lost, gone with the helper: its run was stopped, and the next
     * command starts a new task.
     */
    DISPLAY_LOST,
}

/**
 * What the chat shows and what keeps the task's service up.
 *
 * @property chat the current task, `null` before its first command.
 * @property starting whether a task or its next run is being opened.
 * @property problem what kept the last command from reaching a task, or ended its run, until the
 *   next command.
 * @property queued commands sent and not yet handed to a runtime.
 * @property handed commands handed to the current runtime that it has not yet taken into a turn
 *   (`user/message`); a stop drops them (`TaskRuntime.stop` clears the inbox).
 * @property question the question asked before the task starts, waiting for its answer.
 * @property mainDisplay where the current task runs when that is the main display, in front of
 *   the user; `null` on an agent display or without a task.
 * @property returned the command whose start the user cancelled, for the composer to take back,
 *   until the next command.
 * @property task the current task's id, `null` without a task; its prompts' ids count anew in each
 *   task, so a prompt is named by both.
 * @property displayLost whether the current task's agent display was lost, so that the next
 *   command starts a new task; it stays so while [problem] changes, until the task is forgotten.
 */
internal data class TaskView(
    val chat: ChatState? = null,
    val starting: Boolean = false,
    val problem: TaskProblem? = null,
    val queued: Int = 0,
    val handed: Int = 0,
    val question: StartQuestion? = null,
    val mainDisplay: SurfacePlan.Main? = null,
    val returned: String? = null,
    val task: TaskId? = null,
    val displayLost: Boolean = false,
) {
    /** Whether the task has work: a command on its way, a turn open, or a run that runs or waits. */
    val busy: Boolean
        get() = starting || queued > 0 || handed > 0 || chat?.busy == true

    /**
     * Whether the task can be stopped: a command waits to be handed or waits in the run's inbox
     * (a stop drops it), a run is being opened (the stop is kept until it is open,
     * [TaskController.stop]), runs or waits. So a task told as working ([status]) can be stopped,
     * unless only its log has a turn open.
     */
    val stoppable: Boolean
        get() = starting || queued > 0 || handed > 0 || chat?.stoppable == true

    /** What the task is doing; the chat's status row and the task's notification both say this. */
    val status: TaskStatus
        get() {
            val waiting = (chat?.phase as? Phase.Waiting)?.reason
            return when {
                starting -> TaskStatus.STARTING
                waiting != null -> waitingStatus(waiting)
                busy -> TaskStatus.WORKING
                else -> TaskStatus.IDLE
            }
        }
}

/** What a task is doing, as the user is told it. */
internal enum class TaskStatus {
    /** No work. */
    IDLE,

    /** A task or its next run is being opened. */
    STARTING,

    /** A command is on its way, or the run works. */
    WORKING,

    /** The run waits for the user's answer to a prompt. */
    WAITING_ANSWER,

    /** The run waits for the user to do a step on the phone. */
    WAITING_HANDOFF,

    /** The run waits for the screen to be unlocked. */
    WAITING_UNLOCK,
}

private fun waitingStatus(reason: WaitReason): TaskStatus =
    when (reason) {
        WaitReason.USER -> TaskStatus.WAITING_ANSWER
        WaitReason.HANDOFF -> TaskStatus.WAITING_HANDOFF
        WaitReason.LOCK -> TaskStatus.WAITING_UNLOCK
    }

/**
 * The app's task (one at a time, M1): starts it with the first command, gives it the next ones,
 * opens its next run after a stop, and folds its records and phase into [view].
 *
 * Commands are handled one after the other under one lock, so two quick sends cannot start two
 * tasks, and a command sent while [stop] takes effect waits for the stop and goes to the next run.
 * A stop drops every command sent before it: those handed to the run (the runtime clears its
 * inbox) and those not handed yet. A stop that comes while a run is being opened is kept, and the
 * run is stopped as soon as it is open, before anything is handed to it.
 * A view that missed events still shows the truth (`TaskRuntime.events`): when a record comes after
 * a gap in seq, or the task waits for a prompt the view does not know, the view is rebuilt from the
 * log.
 *
 * Waits for a stop: [newTask], a command sent while a stop takes effect, and a run stopped as it
 * opens all wait under the lock, with no time limit, until the stopped run is [Phase.Stopped]. This
 * relies on a stop always getting there in bounded time: the run's work ends when cancelled and
 * its log's close returns (`AgentLoop.shutDown` then sets the phase in a `finally`). A run that
 * never gets there keeps the lock: the commands after it wait for good, the task stays busy, and
 * only ending the process frees it.
 *
 * Threading: [scope] runs on one thread (the main thread in the app), and every method is called
 * there; the controller's state is touched nowhere else. Runtimes run where [launcher] and the
 * [TaskSession] put them.
 */
@Suppress("TooManyFunctions") // One lock over the task, its runs and its view; the steps share that state.
internal class TaskController(
    private val scope: CoroutineScope,
    private val questions: StartQuestions = StartQuestions(),
    private val launcher: TaskLauncher,
) {
    private val lock = Mutex()
    private val current = MutableStateFlow(TaskView())

    /** The chat as it is now. */
    val view: StateFlow<TaskView> = current.asStateFlow()

    private val shownProblem: (TaskProblem) -> Unit = { problem -> current.update { it.copy(problem = problem) } }

    private var session: TaskSession? = null
    private var runtime: TaskRuntime? = null
    private var stopping: TaskRuntime? = null

    /**
     * Counts the stops; a command sent before the latest one is dropped. Each [stop] counts once,
     * and so does a start the user cancels at its question (the commands sent while it was asked
     * are dropped); a start cancelled by a stop is not counted again, so the commands sent after
     * that stop start the task anew.
     */
    private var stops = 0

    /** Whether the task's agent display was lost: the next command starts a new task. */
    private var displayLost = false

    /** Whether the start just opened was cancelled (by the user, or by a stop); its command is given back. */
    private var startCancelled = false

    /** Whether a run is being opened; [pendingStop] is the stop to give it once it is open. */
    private var opening = false
    private var pendingStop: StopCause? = null
    private var watching: Job? = null

    /** Records heard while a log read was under way; kept until no read is. */
    private val heard = TreeMap<Long, SessionRecord>()
    private var reading = 0

    /** Where the newest log read shown ended (its last seq); a read that ends before it is stale. */
    private var shownLog = 0L

    /**
     * Gives [text] (trimmed; ignored when blank) to the task: starts one first if there is none,
     * opens the next run after a stop. [TaskView.busy] holds from this call on.
     */
    fun send(text: String) {
        val command = text.trim()
        if (command.isEmpty()) return
        val sentAfter = stops
        current.update { it.copy(queued = it.queued + 1, problem = null, returned = null) }
        scope.launch {
            lock.withLock {
                try {
                    val target = runtimeForCommand(sentAfter)
                    if (target != null) {
                        current.update { it.copy(handed = it.handed + 1) }
                        target.followup(UserInput(listOf(Part.Text(command))))
                    } else if (startCancelled) {
                        startCancelled = false
                        current.update { it.copy(returned = command) }
                    }
                } finally {
                    current.update { it.copy(queued = it.queued - 1) }
                }
            }
        }
    }

    /** Answers question [id] before the task starts with [option]; `false` when it no longer takes it. */
    fun answerStart(
        id: Long,
        option: StartOption,
    ): Boolean = questions.answer(id, option)

    /** Answers prompt [id] with [reply]; `false` when the prompt no longer takes it. */
    fun answer(
        id: PromptId,
        reply: UserReply,
    ): Boolean = runtime?.answer(id, reply) ?: false

    /**
     * Stops the task's current run for [cause]: [StopCause.USER] by default, [StopCause.SHUTDOWN]
     * when the app's service goes away. Commands sent before it are dropped; a run being opened is
     * stopped once it is open, for the cause of the first stop that came meanwhile (as a run keeps
     * the first cause it is stopped for). A new task's start is cancelled instead
     * ([StartQuestions.cancel]), as when the user cancels it, unless its session is being made
     * already: its question, if one is asked, is answered [StartOption.CANCEL], and none is asked
     * after the stop, and a command sent after the stop starts the task anew. Otherwise the next
     * command continues the task.
     */
    fun stop(cause: StopCause = StopCause.USER) {
        stops++
        if (opening) {
            pendingStop = pendingStop ?: cause
            questions.cancel()
            return
        }
        val running = runtime ?: return
        stopping = running
        running.stop(cause)
    }

    /**
     * Forgets the task unless it is busy, so the next command starts a new one. Its run is stopped
     * first ([StopCause.USER]) and waited for until [Phase.Stopped], by when it has closed its log
     * and ended its coroutines; only then is the task closed ([TaskSession.close]) and does the
     * view stop following it. A command sent while the run is waited for stays counted
     * ([TaskView.queued]) and goes to the new task.
     */
    fun newTask() {
        scope.launch {
            lock.withLock {
                if (!current.value.busy) forget()
            }
        }
    }

    /** Stops the task's run, waits until it is [Phase.Stopped], closes the task and forgets it. */
    private suspend fun forget() {
        runtime?.let { old ->
            if (old.phase.value !is Phase.Stopped) old.stop(StopCause.USER)
            old.phase.first { it is Phase.Stopped }
        }
        watching?.cancel()
        watching = null
        session?.close()
        session = null
        runtime = null
        stopping = null
        displayLost = false
        heard.clear()
        shownLog = 0L
        // Commands sent meanwhile are counted outside the lock and go to the new task.
        current.update { TaskView(queued = it.queued) }
    }

    /**
     * The current task's agent display is lost: the user is told, a run that runs, or is being
     * opened, is stopped for [StopCause.ERROR], and the next command starts a new task. A run
     * already stopped is left as it is.
     */
    private fun lost() {
        if (displayLost) return
        displayLost = true
        current.update { it.copy(problem = TaskProblem.DISPLAY_LOST, displayLost = true) }
        val running = runtime?.phase?.value?.let { it !is Phase.Stopped } == true
        if (opening || running) stop(StopCause.ERROR)
    }

    /**
     * The run that takes a command sent after stop number [sentAfter]: the current one, or the next
     * one opened; `null` when none opens or a stop came after the command. Waits for a stop to take
     * effect first. A task whose agent display was lost is forgotten first, and a new one started.
     */
    private suspend fun runtimeForCommand(sentAfter: Int): TaskRuntime? {
        stopping?.takeIf { it === runtime }?.phase?.first { it is Phase.Stopped }
        if (sentAfter != stops) return null
        if (displayLost) forget()
        val running = runtime
        val target = if (running != null && running.phase.value !is Phase.Stopped) running else opened()
        return target?.takeIf { sentAfter == stops }
    }

    /**
     * Opens the task's next run (its first one when there is no task) and shows it; a stop that
     * came meanwhile stops it, and this returns once it is [Phase.Stopped]. A start cancelled (by
     * the user, or by a stop) opens nothing and shows no problem; the commands sent meanwhile are
     * dropped, when a stop cancelled it only those sent before the stop.
     */
    private suspend fun opened(): TaskRuntime? {
        val known = session
        opening = true
        current.update { it.copy(starting = true) }
        try {
            val next =
                guarded(shownProblem) {
                    if (known != null) StartedTask(known, known.resume(scope)) else newTaskUnlessCancelled()
                }
            next?.let { watch(it.session, it.runtime) }
            val cause = pendingStop
            if (next != null && cause != null) {
                stopping = next.runtime
                next.runtime.stop(cause)
                next.runtime.phase.first { it is Phase.Stopped }
            }
            return next?.runtime
        } finally {
            opening = false
            pendingStop = null
            current.update { it.copy(starting = false) }
        }
    }

    /**
     * A new task from the launcher, its questions before the start shown meanwhile; `null` when its
     * start was cancelled, by the user or by a stop.
     */
    private suspend fun newTaskUnlessCancelled(): StartedTask? {
        questions.begin()
        val shown =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                questions.current.collect { asked -> current.update { it.copy(question = asked) } }
            }
        try {
            return launcher.start(scope)
        } catch (
            @Suppress("SwallowedException") cancelled: StartCancelledException,
        ) {
            // Not a failure: no problem is shown. The user's cancel counts as a stop; a stop counted itself.
            if (pendingStop == null) stops++
            startCancelled = true
            return null
        } finally {
            shown.cancel()
            current.update { it.copy(question = null) }
        }
    }

    /**
     * Shows [next], the current run of [task]: subscribes to its events first, then reads the log,
     * so every record reaches the view one way or the other (seq keeps one of each). Follows the
     * loss of the task's agent display until the next run is shown or the task is forgotten.
     */
    private suspend fun watch(
        task: TaskSession,
        next: TaskRuntime,
    ) {
        watching?.cancel()
        session = task
        runtime = next
        current.update { it.copy(handed = 0, mainDisplay = task.plan as? SurfacePlan.Main, task = next.id) }
        val job = Job(scope.coroutineContext[Job])
        watching = job
        val shown = CoroutineScope(scope.coroutineContext + job)
        shown.launch(start = CoroutineStart.UNDISPATCHED) { next.events.collect { show(task, it) } }
        rebuild(task)
        shown.launch { next.phase.collect { phased(task, it) } }
        shown.launch { task.lost.collect { lost() } }
    }

    private suspend fun phased(
        task: TaskSession,
        phase: Phase,
    ) {
        val chat = current.value.chat ?: ChatState(cards = task.cards)
        val unknown = phase is Phase.Waiting && phase.promptId != null && phase.promptId !in chat.prompts
        if (unknown) {
            rebuild(task)
        } else {
            showChat(chat.phase(phase))
        }
    }

    /** Folds [event]'s record in (cards come from the records); one after a gap in seq rebuilds the view instead. */
    private suspend fun show(
        task: TaskSession,
        event: LoopEvent,
    ) {
        if (event !is LoopEvent.Recorded) return
        if (reading > 0) heard[event.record.seq] = event.record
        val chat = current.value.chat ?: ChatState(cards = task.cards)
        if (chat.follows(event.record)) showChat(chat.recorded(event.record)) else rebuild(task)
    }

    /**
     * Rebuilds the view from [task]'s log and the records heard while it was read. A record is in
     * the file before its event is sent, so only a record appended during the read can be missing
     * from it (cut off as a torn last line).
     *
     * Reads overlap (a gap and an unknown prompt each start one) and may end in any order: a read
     * whose log ends before that of a read already shown is dropped, since showing it could take
     * back records only that newer log holds (ones whose events were lost). Order by where the log
     * ends, not by when the read started: reads run off this thread.
     */
    private suspend fun rebuild(task: TaskSession) {
        reading++
        val log =
            try {
                guarded(shownProblem) { task.log() }
            } finally {
                reading--
            }
        if (log != null && log.lastSeq >= shownLog) {
            shownLog = log.lastSeq
            val records = TreeMap(heard)
            log.records.forEach { records.putIfAbsent(it.seq, it) }
            val phase = runtime?.phase?.value ?: Phase.Idle
            showChat(ChatState.of(records.values, phase, task.cards).through(log.lastSeq))
        }
        if (reading == 0) heard.clear()
    }

    /**
     * Shows [chat]: the commands it took since the view before are no longer handed, and a stopped
     * run takes none of those left.
     */
    private fun showChat(chat: ChatState) {
        current.update { view ->
            val taken = (chat.commands - (view.chat?.commands ?: 0)).coerceAtLeast(0)
            val handed = if (chat.phase is Phase.Stopped) 0 else (view.handed - taken).coerceAtLeast(0)
            view.copy(chat = chat, handed = handed)
        }
    }
}

private const val TAG = "PhoneAgentTask"

/** [action]'s result, or `null` with the [problem] reported. Cancellation propagates. */
@Suppress("TooGenericExceptionCaught") // Any failure becomes a problem shown; only its class is logged.
private suspend fun <T : Any> guarded(
    problem: (TaskProblem) -> Unit,
    action: suspend () -> T?,
): T? =
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (unavailable: TaskUnavailableException) {
        problem(unavailable.reason)
        null
    } catch (io: IOException) {
        Log.w(TAG, "task log unusable (${io.javaClass.name})")
        problem(TaskProblem.STORAGE)
        null
    } catch (failure: Exception) {
        Log.w(TAG, "task failed (${failure.javaClass.name})")
        problem(TaskProblem.UNEXPECTED)
        null
    }
