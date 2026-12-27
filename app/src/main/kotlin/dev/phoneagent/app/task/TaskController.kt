package dev.phoneagent.app.task

import android.util.Log
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.session.SessionBusyException
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * One task: the way to open the next run of it after a stop (phase1 §3.7: the task goes on in a
 * new runtime on the same log), and its log.
 */
internal interface TaskSession {
    /**
     * Opens the next run of the task on its log, running in [scope]; it waits for the next command.
     * Called only after the task's run stopped in this process (no task outlives it here): the
     * input that run had queued before its stop is dropped, also when the stop was given up at its
     * deadline (`AgentLoop.resume`'s `afterStop`).
     */
    suspend fun resume(scope: CoroutineScope): TaskRuntime

    /** The task's log as written so far. Throws [IOException] when it cannot be read. */
    suspend fun log(): SessionLog

    /** The cards of the task's tools. */
    val cards: StepCards

    /** The ChatGPT sign-in its model's requests go out with, `null` when they use none. */
    val signIn: SecretRef? get() = null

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
    /** Starts a new task with [options] whose runtime runs in [scope]. */
    suspend fun start(
        scope: CoroutineScope,
        options: TaskOptions,
    ): StartedTask
}

/**
 * How a task opens: a task of the chat's with the defaults, one the computer started
 * ([TaskController.run]) with what it asked for.
 *
 * @property unattended whether no one watches the phone: what needs confirming is refused.
 * @property maxSteps the most steps a turn may take, `null` for the launcher's own limit; a larger
 *   number than that limit does not raise it.
 * @property planned whether the start goes through the steps before it ([StartSteps]): where the
 *   task runs, and the questions asked first. One the computer started does not: it runs on the
 *   main display and asks nothing, as the computer is answered at once and no one may be there to
 *   answer.
 */
internal data class TaskOptions(
    val unattended: Boolean = false,
    val maxSteps: Int? = null,
    val planned: Boolean = true,
)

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

    /**
     * The run before has not let go of the task's log yet: one of its writes is still under way
     * (`SessionBusyException`), so the next run cannot open it. The command is given back
     * ([TaskView.unsent]); sending it again once that write ended works.
     */
    STILL_SAVING,

    /** Anything else; only its class was logged. */
    UNEXPECTED,

    /**
     * The task's agent display was lost, gone with the helper: its run was stopped, and the next
     * command starts a new task.
     */
    DISPLAY_LOST,

    /**
     * The user is signing in to ChatGPT ([TaskController.holdForSignIn]): no task starts or goes on
     * until that is over. The command is given back ([TaskView.unsent]).
     */
    SIGNING_IN,

    /**
     * The main model uses a ChatGPT sign-in that is missing or ended: the user has to sign in. The
     * command is given back ([TaskView.unsent]), as it is for the two below.
     */
    SIGN_IN_NEEDED,

    /** The user signed in to ChatGPT without letting this app use the plan. */
    PLAN_DISABLED,

    /** The ChatGPT sign-in cannot be read now; it may be later. */
    SIGN_IN_UNREADABLE,
    ;

    /** Whether the command it kept from a task is given back: sending it again once this is over works. */
    val givesBack: Boolean
        get() =
            when (this) {
                STILL_SAVING, SIGNING_IN, SIGN_IN_NEEDED, PLAN_DISABLED, SIGN_IN_UNREADABLE -> true
                NO_MODEL, KEY_MISSING, STORAGE, UNEXPECTED, DISPLAY_LOST -> false
            }
}

/**
 * Commands given back for the composer.
 *
 * @property commands the commands, oldest first.
 * @property given how many commands were given back so far, those taken included; it only grows,
 *   so a command given back after the composer took the commands before is told apart from them,
 *   also when the commands are equal to those taken.
 */
internal data class Unsent(
    val commands: List<String> = emptyList(),
    val given: Long = 0,
) {
    /** These with [command] given back after them. */
    operator fun plus(command: String): Unsent = Unsent(commands + command, given + 1)

    /** These taken: no commands, and the count kept. */
    fun taken(): Unsent = copy(commands = emptyList())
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
 * @property task the current task's id, `null` without a task; its prompts' ids count anew in each
 *   task, so a prompt is named by both.
 * @property displayLost whether the current task's agent display was lost, so that the next
 *   command starts a new task; it stays so while [problem] changes, until the task is forgotten.
 * @property origin who opened the task.
 * @property started for a task the computer started ([TaskController.run]), also once it became
 *   the phone's own, its number among those this controller started, from 1: known as it starts
 *   opening, before [task] is, so it names the task while it opens; `null` for any other task.
 * @property working for a computer's task, whether it has a call queued or running
 *   ([ExternalTasks.working]).
 * @property unsent commands given back for the composer ([Unsent]): one the next run could not take
 *   because the run before still wrote the task's log ([TaskProblem.STILL_SAVING]), one a ChatGPT
 *   sign-in under way or no longer good kept back ([TaskProblem.givesBack]), and one whose start was cancelled
 *   (by the user at its question, or by a stop); kept, also across
 *   [TaskController.newTask], a computer's task taking the slot and giving it back, and a task the
 *   computer starts ([TaskController.run]), until [TaskController.takeUnsent] takes them, once.
 */
internal data class TaskView(
    val chat: ChatState? = null,
    val starting: Boolean = false,
    val problem: TaskProblem? = null,
    val queued: Int = 0,
    val handed: Int = 0,
    val question: StartQuestion? = null,
    val mainDisplay: SurfacePlan.Main? = null,
    val task: TaskId? = null,
    val displayLost: Boolean = false,
    val origin: TaskOrigin = TaskOrigin.CHAT,
    val started: Int? = null,
    val working: Boolean = false,
    val unsent: Unsent = Unsent(),
) {
    /**
     * Whether the task has work: a command on its way, a turn open (not one a stopped run left
     * open, [ChatState.busy]), or a run that runs or waits. A computer's task has work only while it
     * has a call queued or running: its turn stays open while it waits for the computer's next call,
     * which is no work of the phone's.
     */
    val busy: Boolean
        get() =
            starting || queued > 0 || handed > 0 ||
                if (origin == TaskOrigin.COMPUTER) working else chat?.busy == true

    /**
     * Whether the task can be stopped: a command waits to be handed or waits in the run's inbox
     * (a stop drops it), a run is being opened (the stop is kept until it is open,
     * [TaskController.stop]), runs or waits. So a task told as working ([status]) can be stopped,
     * unless only its log has a turn open.
     */
    val stoppable: Boolean
        get() = starting || queued > 0 || handed > 0 || chat?.stoppable == true

    /**
     * Whether a command sent now goes into the task shown ([TaskController.send]): not into one the
     * computer opened ([TaskOrigin.takesCommands]), nor once its agent display is lost; such a
     * command starts a new task.
     */
    val takesCommands: Boolean
        get() = origin.takesCommands && !displayLost

    /**
     * Whether it waits for the answer to a card whose send the policy cannot check
     * (`ConfirmCard.unverifiable`): what the task's notification and the tool server's both say.
     */
    val waitsUnverifiable: Boolean
        get() =
            status == TaskStatus.WAITING_ANSWER &&
                (chat?.waitingFor as? PendingPrompt.Confirm)?.card?.unverifiable == true

    /**
     * Whether the current task runs unattended ([ChatState.unattended]): what needs the user is
     * refused at once, so the chat says so for as long as it shows the task.
     */
    val unattended: Boolean
        get() = chat?.unattended == true

    /** Whether the current run is working on a retry of a failed model request. */
    val retryingModel: Boolean
        get() = chat?.let { it.retrying && it.phase is Phase.Running } == true

    /**
     * What the task is doing; the chat's status row and the task's notification both say this. A
     * start whose question waits ([question]) waits for the user: nothing is done until the answer.
     */
    val status: TaskStatus
        get() {
            val waiting = (chat?.phase as? Phase.Waiting)?.reason
            return when {
                question != null -> TaskStatus.WAITING_ANSWER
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

    /** The run waits for the user's answer to a prompt, or a start for the answer to its question. */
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
 * The view follows the task's runs through a [ChatFollower].
 *
 * The slot is shared with a computer's tasks ([serve]): one takes it ([claimForClient]) when no
 * task of the phone's own has work and no command is on its way; the phone's idle task is stopped
 * and dropped for it. The chat then shows the computer's task, whose prompts [answer] answers.
 * The phone always wins: [stop] and [newTask] pause the computer ([ExternalTasks.pause]), and a
 * command pauses it, waits for its run to stop and goes to a new task of the phone's own, never
 * to the computer's. Once the server no longer serves its tasks ([serve] with others or `null`),
 * its latest run, until it has stopped, still holds the slot: no computer's task takes it, and a
 * command waits for it as for the computer's run.
 *
 * The computer may also start a task like the chat's ([run], `task_run`), when the slot is free as
 * for a computer's task and the computer's own tool task is not open; it follows it, and that task
 * alone, by its id ([find]). The phone wins there too: [stop] stops it and pauses the computer, and
 * a command stops it, waits for its run to stop and goes to a new task of the phone's own.
 *
 * The computer's tasks end with the server that served them ([serve]): once it closes, the
 * computer finds none of them any more, and a task it started becomes the phone's own, its run
 * stopped ([StopCause.SERVER_CLOSED]) when it has work. A server started anew counts as closed, so
 * pairing another computer stops the task the first one started; only one started anew for the same
 * computer, which its owner names, keeps the task that computer started, for the next server.
 *
 * While the user signs in to ChatGPT ([holdForSignIn]) no task starts or goes on, wherever it runs:
 * a command is given back ([TaskProblem.SIGNING_IN]) and the computer finds the slot taken.
 *
 * Waits for a stop: [newTask], a command sent while a stop takes effect, and a run stopped as it
 * opens all wait under the lock until the stopped run is [Phase.Stopped]. The runtime gets there
 * within its stop deadline (`LoopConfig.stopDeadlineMs`), also when the run's work ignores its
 * cancellation or its log hangs: it then writes nothing more and leaves the log as a crash leaves
 * it, and the next command opens the next run as usual, which repairs the log first. While a write
 * of the run given up is still under way, the next run cannot open the log: the command is given
 * back ([TaskProblem.STILL_SAVING]) and can be sent again. Left open (phase1 §3.7): the log is
 * owned within this process only.
 *
 * Threading: [scope] runs on one thread (the main thread in the app), and every method is called
 * there but [claimForClient] and [run], which move there, and [find], which may be called on any
 * thread; the controller's state is touched nowhere else.
 * Runtimes run where [launcher], the [TaskSession] and the computer's tasks put them.
 */
@Suppress("TooManyFunctions") // One lock over the task, its runs and its view; the steps share that state.
internal class TaskController(
    private val scope: CoroutineScope,
    private val questions: StartQuestions = StartQuestions(),
    private val launcher: TaskLauncher,
) : SharedTaskSlot {
    private val lock = Mutex()
    private val current = MutableStateFlow(TaskView())

    /** The chat as it is now. */
    val view: StateFlow<TaskView> = current.asStateFlow()

    private val shownProblem: (TaskProblem) -> Unit = { problem -> current.update { it.copy(problem = problem) } }

    /** The task the chat shows. */
    private val showing = ShownTask(scope, current, shownProblem, ::lost)

    /** Where the controller's work runs, for a caller elsewhere: [scope]'s, without its job. */
    private val controllerThread = scope.coroutineContext.minusKey(Job)

    /** The computer's tasks while the MCP server runs ([serve]). */
    private var served: ExternalTasks? = null

    /** The computer the latest [serve] named; that of [served] while it is not `null`. */
    private var servedFor: Any? = null

    /**
     * The computer a task it started is kept for while no server is served ([serve]): the server
     * closed to start anew for it. `null` when none is kept.
     */
    private var heldFor: Any? = null

    /** Counts the servers that closed; a task [run] starts for one that closed meanwhile is not followed. */
    private var closings = 0

    /** Whether the server served started closing ([closing], on any thread) and [serve] was not called since. */
    @Volatile
    private var draining = false

    /**
     * Where [closing]'s mark and a [run]'s hand-off of its task meet ([handedOver]): held only for
     * that mark, and for following the task and giving it its command, never across a suspension.
     */
    private val handOff = Any()

    /** The latest run of the computer's tasks served before [served] ([serve]). */
    private var before: TaskRuntime? = null

    /** [before] until it has stopped. */
    private val holding: TaskRuntime? get() = before?.takeIf { it.phase.value !is Phase.Stopped }
    private var observing: Job? = null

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

    /** Whether a ChatGPT sign-in holds the slot ([holdForSignIn]). */
    private var signingIn = false

    /** Counts the tasks [run] started; [runShown] is the number of the one shown, until it is forgotten. */
    private var runs = 0
    private var runShown: Int? = null

    /**
     * The closes of tasks that gave the slot to the computer ([claimForClient]) and no planned
     * start waited for yet, until each has ended: such a task holds its agent display until then,
     * so the next planned one waits ([newTaskUnlessCancelled]).
     */
    private var givingWay = emptyList<Job>()

    /** Whether a run is being opened; [pendingStop] is the stop to give it once it is open. */
    private var opening = false
    private var pendingStop: StopCause? = null

    /** Pauses the computer's [tasks], asked for before this returns ([ExternalTasks.pause]). */
    private fun pause(tasks: ExternalTasks) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { tasks.pause() }
    }

    /**
     * Whether the user paused the computer, or asked for a pause, since its pauses counted
     * [requests] ([ExternalTasks.pauseRequests]).
     */
    private fun pausedSince(requests: Long?): Boolean = served?.paused == true || served?.pauseRequests != requests

    /**
     * Gives [text] (trimmed; ignored when blank) to the task: starts one first if there is none,
     * opens the next run after a stop. [TaskView.busy] holds from this call on. A computer's task
     * does not take it: the computer is paused, and the command goes to a new task. Neither does a
     * task the computer started ([run]) shown as the command is sent: it is stopped, and the
     * command goes to a new task, also when the task became the phone's own (its server closed)
     * before the command's turn came. A command the next run cannot take yet because the run
     * before still writes the log, or whose start is cancelled, or one whose turn comes while the
     * user signs in to ChatGPT ([holdForSignIn]) or whose task needs that first, is given back
     * ([TaskView.unsent]), not dropped.
     */
    fun send(text: String) {
        val command = text.trim()
        if (command.isEmpty()) return
        val sentAfter = stops
        val fromRun = runShown.takeIf { current.value.origin == TaskOrigin.RUN }
        current.update { it.copy(queued = it.queued + 1, problem = null) }
        scope.launch {
            lock.withLock {
                var givenBack = false
                try {
                    val refused: (TaskProblem) -> Unit = { problem ->
                        givenBack = problem.givesBack
                        shownProblem(problem)
                    }
                    val target =
                        if (signingIn) {
                            refused(TaskProblem.SIGNING_IN)
                            null
                        } else {
                            runtimeForCommand(sentAfter, fromRun, refused)
                        }
                    if (target != null) {
                        current.update { it.copy(handed = it.handed + 1) }
                        target.followup(UserInput(listOf(Part.Text(command))))
                    } else if (startCancelled) {
                        startCancelled = false
                        givenBack = true
                    }
                } finally {
                    current.update {
                        it.copy(queued = it.queued - 1, unsent = if (givenBack) it.unsent + command else it.unsent)
                    }
                }
            }
        }
    }

    /**
     * Keeps every task from starting and from going on, on whatever display it runs, until the hold
     * returned is closed: for the time a ChatGPT sign-in page may be in front of the user, which no
     * task may read. A command sent meanwhile is given back with [TaskProblem.SIGNING_IN], which is
     * shown until the hold is closed, and the computer is told the slot is taken.
     *
     * `null`, holding nothing, unless nothing of any task is under way: while the task shown has
     * work or its run has not stopped yet, a command is on its way, a computer's tool task is open
     * or being opened (its next call would not ask for the slot again), a run of the server before
     * has not stopped, or another sign-in holds the slot. Closing a hold again does nothing. Both
     * on the controller's thread.
     */
    fun holdForSignIn(): AutoCloseable? {
        val stopping =
            showing.stopping
                ?.takeIf { it === showing.runtime }
                ?.phase
                ?.value
        val under = current.value.busy || opening || lock.isLocked || stopping?.let { it !is Phase.Stopped } == true
        val computers = served?.open != null || served?.opening == true || holding != null
        if (signingIn || under || computers) return null
        signingIn = true
        var open = true
        return AutoCloseable {
            if (open) {
                open = false
                signingIn = false
                current.update { if (it.problem == TaskProblem.SIGNING_IN) it.copy(problem = null) else it }
            }
        }
    }

    /** Answers question [id] before the task starts with [option]; `false` when it no longer takes it. */
    fun answerStart(
        id: Long,
        option: StartOption,
    ): Boolean = questions.answer(id, option)

    /** Takes the commands given back ([TaskView.unsent]), for the composer to show again; once. */
    fun takeUnsent(): List<String> = current.getAndUpdate { it.copy(unsent = it.unsent.taken()) }.unsent.commands

    /** Answers prompt [id] with [reply]; `false` when the prompt no longer takes it. */
    fun answer(
        id: PromptId,
        reply: UserReply,
    ): Boolean = showing.runtime?.answer(id, reply) ?: false

    /**
     * Answers prompt [id] of [task] with [reply], as [answer] does, but only while [task] is the
     * current task's: prompt ids count anew in each task, so an id alone may name another task's
     * prompt. `false` when [task] is not the current task, or the prompt no longer takes it.
     */
    fun answer(
        task: TaskId,
        id: PromptId,
        reply: UserReply,
    ): Boolean = showing.runtime?.takeIf { it.id == task }?.answer(id, reply) ?: false

    /**
     * Stops the task's current run for [cause]: [StopCause.USER] by default, [StopCause.SHUTDOWN]
     * when the app's service goes away. Commands sent before it are dropped; a run being opened is
     * stopped once it is open, for the cause of the first stop that came meanwhile (as a run keeps
     * the first cause it is stopped for). A new task's start is cancelled instead
     * ([StartQuestions.cancel]), as when the user cancels it, unless its session is being made
     * already: its question, if one is asked, is answered [StartOption.CANCEL], and none is asked
     * after the stop, and a command sent after the stop starts the task anew. Otherwise the next
     * command continues the task. A computer's task is not stopped but paused, whatever the cause:
     * the server stops it and refuses the computer's calls until the user allows them. The user's
     * stop of a task the computer started ([run]) pauses the computer too, as the stop is given:
     * the computer starts no task in its place until the user allows it again. A pause is asked
     * for ([ExternalTasks.pauseRequests]) before this returns. Once the server served starts
     * closing ([closing]), and while no server is served and such a task is kept for the next
     * ([serve]), the user's stop makes it the phone's own as well, which no computer finds again.
     * While a server closes, that is as soon as the stop is given for following it, and once that
     * server is let go for the rest ([serve]), so its closing still waits for the stop to be
     * recorded; until it is let go, the stop still pauses it, and the server's next start begins
     * paused. Once it is let go, with such a task kept for the next, there is no computer left to
     * pause.
     */
    fun stop(cause: StopCause = StopCause.USER) {
        stops++
        val running = showing.runtime
        val origin = current.value.origin
        if (origin == TaskOrigin.RUN && cause == StopCause.USER) {
            served?.let(::pause)
            if (heldFor != null) {
                heldFor = null
                showing.untrack()
                current.update { it.copy(origin = TaskOrigin.CHAT) }
            } else if (draining) {
                // Not kept then, its server's closing makes it the phone's own and waits for this stop.
                showing.untrack()
            }
        }
        when {
            origin == TaskOrigin.COMPUTER -> {
                served?.let(::pause)
            }

            opening -> {
                pendingStop = pendingStop ?: cause
                questions.cancel()
            }

            running != null -> {
                showing.stopping = running
                running.stop(cause)
            }
        }
    }

    /**
     * Stops the task shown when its model uses the ChatGPT sign-in [ref], or one being opened when
     * [next], the sign-in new tasks use, is [ref]; returns once its run is [Phase.Stopped]. For
     * before the user signs out of [ref]: the stop is theirs ([stop]). The task stays, and goes on
     * once they signed in again.
     */
    suspend fun stopUsing(
        ref: SecretRef,
        next: SecretRef?,
    ) {
        val used = showing.session?.signIn ?: next.takeIf { opening }
        val stopped = showing.runtime?.phase?.value is Phase.Stopped
        if (used != ref || (stopped && !opening)) return
        stop()
        // A run being opened is given the stop, and has stopped, by the end of its opening.
        current.first { !it.starting }
        showing.runtime?.phase?.first { it is Phase.Stopped }
    }

    /**
     * Forgets the task unless it is busy, so the next command starts a new one. Its run is stopped
     * first ([StopCause.USER]; a computer's task after pausing the computer) and waited for until
     * [Phase.Stopped], by when it has closed its log and ended its coroutines, or, past the stop
     * deadline, given them up (its log then takes no more writes); only then is the task closed
     * ([TaskSession.close]) and does the view stop following it. A command sent while the run is
     * waited for stays counted ([TaskView.queued]) and goes to the new task.
     */
    fun newTask() {
        scope.launch {
            lock.withLock {
                val view = current.value
                if (!view.busy) leave(pausing = view.origin == TaskOrigin.COMPUTER)
            }
        }
    }

    /**
     * Stops the task's run (unless a stop was given to it already), waits until it is
     * [Phase.Stopped], closes the task and forgets it.
     */
    private suspend fun forget() {
        showing.runtime?.let { old ->
            if (old.phase.value !is Phase.Stopped && showing.stopping !== old) old.stop(StopCause.USER)
            old.phase.first { it is Phase.Stopped }
        }
        val task = showing.session
        dropShown()
        task?.close()
        // Commands sent meanwhile are counted outside the lock and go to the new task; commands
        // given back stay for the composer.
        current.update { TaskView(queued = it.queued, unsent = it.unsent) }
    }

    /** Stops following the task the chat shows and forgets it; waits for nothing and closes nothing. */
    private fun dropShown() {
        showing.forget()
        before = null
        displayLost = false
        runShown = null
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
        val running =
            showing.runtime
                ?.phase
                ?.value
                ?.let { it !is Phase.Stopped } == true
        if (opening || running) stop(StopCause.ERROR)
    }

    /**
     * Shares the slot with the computer's tasks of [tasks] from now on, no longer with those of the
     * server before; `null` while the MCP server does not run. Shows the runs of the computer's task
     * that holds the slot, and whether it has work, as [tasks] tell them. Called by the server's
     * owner, on the controller's thread.
     *
     * When a server was served until now, it closed. A task the computer started that it follows
     * ([run]) is kept when the server was served for [computer] (not `null`, by `equals`): with
     * [tasks] `null`, it stays the computer's, untouched, until the next call, which keeps it for
     * good when it serves tasks for the same [computer]; the user's stop meanwhile ([stop]) makes it
     * the phone's own. Otherwise, and also for a task kept that the next call does not keep, from
     * this call on [find] gives none of the tasks the computer followed, and, under the lock (after
     * a [run] under way), a task the computer started becomes the phone's own ([TaskOrigin.CHAT])
     * and, when it has work, its run is stopped with [StopCause.SERVER_CLOSED]; the commands on
     * their way are kept. Returns the job that does it, which ends once that stop is recorded
     * ([Phase.Stopped]); `null` when no server was served and no task was kept, or the task is kept.
     * The computer's tool task is never kept: it ends with its server.
     */
    override fun serve(
        tasks: ExternalTasks?,
        computer: Any?,
    ): Job? {
        observing?.cancel()
        draining = false
        val closed = served
        val owner = if (closed != null) servedFor else heldFor
        closed?.let { old -> before = old.latest.value?.takeIf { it.phase.value !is Phase.Stopped } ?: before }
        served = tasks
        servedFor = computer
        heldFor = null
        if (current.value.origin == TaskOrigin.COMPUTER) {
            current.update { it.copy(working = tasks?.working?.value == true) }
        }
        observing = tasks?.let(::observe)
        if (closed != null) closings++
        return if (closed == null && owner == null) null else closedFor(owner, tasks != null, computer)
    }

    /**
     * Shows the runs of the computer's task that holds the slot, and whether it has work, as
     * [tasks] tell them, until cancelled.
     */
    private fun observe(tasks: ExternalTasks): Job =
        scope.launch {
            launch {
                tasks.working.collect { working ->
                    if (current.value.origin == TaskOrigin.COMPUTER) {
                        current.update { it.copy(working = working) }
                    }
                }
            }
            tasks.latest.collect { run ->
                if (run != null) {
                    lock.withLock {
                        val task = showing.session
                        if (run.id == showing.computer && run !== showing.runtime && task != null) {
                            showing.watch(task, run)
                        }
                    }
                }
            }
        }

    /**
     * What [serve] does once the server before closed, or a task kept for [owner] is not served
     * any more: keeps the task the computer started when [owner] is [computer], for the next server
     * unless [served] already; otherwise lets the computer's tasks go, and returns the job that
     * stops the one it started ([ShownTask.serverClosed]).
     */
    private fun closedFor(
        owner: Any?,
        served: Boolean,
        computer: Any?,
    ): Job? {
        if (owner != null && owner == computer && keepable()) {
            if (!served) heldFor = computer
            return null
        }
        showing.untrack()
        return scope.launch { lock.withLock { showing.serverClosed() }?.phase?.first { it is Phase.Stopped } }
    }

    /** Whether the task shown is one the computer started ([run]) and follows, so a restart may keep it. */
    private fun keepable(): Boolean = current.value.origin == TaskOrigin.RUN && showing.tracked.value != null

    /**
     * Takes the slot for the computer's task [task] unless the phone's task (or one the computer
     * started) has work, a command is on its way, the controller is busy with one, no computer's
     * tasks are served, the user signs in to ChatGPT ([holdForSignIn]), the user paused the
     * computer or asked for a pause ([ExternalTasks.paused]:
     * told as soon as asked for, before the pause has gone through), or the latest run of those
     * served before has not stopped: the task shown before is stopped (not waited for) and
     * dropped, and closed once its run has stopped ([closeOnceStopped]); the chat shows [shown] and
     * its runs from now on, which the computer may follow ([find]). Commands given back
     * ([TaskView.unsent]) stay for the composer.
     */
    override suspend fun claimForClient(
        task: TaskId,
        shown: TaskSession,
    ): Boolean =
        withContext(controllerThread) {
            if (!lock.tryLock()) return@withContext false
            try {
                val view = current.value
                val phones = view.origin != TaskOrigin.COMPUTER && view.busy
                val tasks = served
                val taken =
                    signingIn || opening || view.queued > 0 || view.starting || phones || tasks == null ||
                        tasks.paused || holding != null
                if (!taken) {
                    val old = showing.session
                    val run = showing.runtime
                    run?.takeIf { it.phase.value !is Phase.Stopped }?.stop(StopCause.USER)
                    dropShown()
                    if (old != null) closeLater(old, run)
                    showing.session = shown
                    showing.computer = task
                    val ender: suspend () -> TaskRuntime? = { withContext(controllerThread) { served }?.end(task) }
                    showing.track(TrackedTask(task, shown, commanded = false, ender))
                    val working = served?.working?.value == true
                    // Commands given back stay for the composer.
                    current.update { TaskView(origin = TaskOrigin.COMPUTER, working = working, unsent = it.unsent) }
                }
                !taken
            } finally {
                lock.unlock()
            }
        }

    /**
     * The server served starts closing: from now on until [serve], [run] opens no task, and a task
     * it opens is not followed and gets no command, as when the server closed. Called on any
     * thread; it only marks the server closing, as one decision with a [run]'s hand-off of its
     * task ([handedOver]): it waits for that hand-off, which never suspends, and not for the slot's
     * thread.
     */
    override fun closing() {
        synchronized(handOff) { draining = true }
    }

    /**
     * The computer's task [task] took the slot ([claimForClient]) and did not open: unless another
     * task took the slot since, or a run of [task] was shown meanwhile, the chat shows no task
     * again (commands given back, [TaskView.unsent], stay for the composer), the computer no longer
     * finds [task], and [task] is closed. Called on any thread, with
     * the computer's tasks under their lock, so it does that later, under the controller's lock.
     */
    override fun withdraw(task: TaskId) {
        scope.launch {
            val withdrawn =
                lock.withLock {
                    val shown = showing.session
                    if (showing.computer != task || showing.runtime != null) return@withLock null
                    dropShown()
                    // Commands given back stay for the composer.
                    current.update { TaskView(queued = it.queued, unsent = it.unsent) }
                    shown
                }
            withdrawn?.close()
        }
    }

    /**
     * Starts a task the computer asked for (`task_run`) with [command], opened with [options],
     * unless the slot is taken:
     * - [RunStart.Busy] while the phone's task (or one the computer started) has work, a command is
     *   on its way, the controller is busy with one, the user signs in to ChatGPT
     *   ([holdForSignIn]), no computer's tasks are served (the server closed), the server served
     *   started closing ([closing]), the user paused the computer
     *   ([ExternalTasks.paused]), the latest run of those served before has not stopped (as for
     *   [claimForClient], this never waits for the slot), or the computer's tool task is being opened
     *   ([ExternalTasks.opening]: it may hold the slot already, its run not shown yet);
     * - [RunStart.ClientBusy] while the computer's own tool task is open ([ExternalTasks.open]).
     *
     * Else the task shown gives way as for [newTask] (the computer's tool task, which has ended,
     * without pausing the computer), and the new task opens, is shown and is given [command]; but
     * a stop given while the task shown gives way, or the user pausing the computer meanwhile
     * ([ExternalTasks.pauseRequests]: counted as soon as asked for, and still once the computer is
     * allowed again), opens no task, and this is [RunStart.Busy]. It
     * opens unplanned ([TaskOptions.planned]): on the main display, asking nothing, as no one may
     * be there to answer. A stop that comes while it opens stops it, and [command] is dropped.
     * [RunStart.Unavailable] when it cannot open: the chat then shows no task, and no problem (the
     * computer is told).
     *
     * It runs on the controller's thread under the lock, in [scope], so cancelling the call does
     * not cut it short: the slot is left whole, the task started or the slot as it was. The server
     * closing meanwhile, from the moment it starts ([closing], then [serve]), ends it: closed while
     * the task shown gives way, no task opens and this is [RunStart.Busy]; closed while the new task
     * opens, that task is not followed, gets no command, and its run is stopped
     * ([StopCause.SERVER_CLOSED]) before the lock is let go.
     */
    override suspend fun run(
        command: String,
        options: TaskOptions,
    ): RunStart =
        scope
            .async {
                if (!lock.tryLock()) return@async RunStart.Busy
                try {
                    // Read before the first suspension (leave): a server that closes from here on
                    // closed for this task.
                    val since = closings
                    // Read before the first suspension too: a pause asked for from here on came
                    // after this task was.
                    val pauses = served?.pauseRequests
                    // Opening before open: the tool task is published open first and its opening is
                    // over last, so once it reads over, open shows the task (both read on any thread).
                    val toolOpening = served?.opening == true
                    val open = served?.open
                    when {
                        toolOpening || takenForRun() -> {
                            RunStart.Busy
                        }

                        open != null -> {
                            RunStart.ClientBusy(open)
                        }

                        else -> {
                            val stopsBefore = stops
                            leave(pausing = false)
                            when {
                                closings != since || draining -> RunStart.Busy

                                // The user stopped the task shown, or paused the computer, while it gave way.
                                // Both count at once, before the pause has gone through, and stay
                                // counted once the computer is allowed again.
                                stops != stopsBefore || pausedSince(pauses) -> RunStart.Busy

                                else -> started(command, options, since, pauses)
                            }
                        }
                    }
                } finally {
                    lock.unlock()
                }
            }.await()

    /**
     * Whether [run] finds the slot taken, the computer's tool task aside: the phone's task (or one
     * the computer started) has work, a command is on its way, no server is served, it started
     * closing or the user paused it ([ExternalTasks.paused]), or the latest run of the server before
     * has not stopped. Then the task shown is left alone.
     */
    private fun takenForRun(): Boolean {
        val view = current.value
        val phones = view.origin != TaskOrigin.COMPUTER && view.busy
        val tasks = served
        return signingIn || tasks == null || draining || tasks.paused || view.queued > 0 || phones || holding != null
    }

    /**
     * Opens the task a `task_run` asks for, with [options], once the task shown gave way, and shows
     * it. Unless the server that asked for it closed since closing number [since], or started
     * closing, it is followed and, unless a stop came, given [command]; else its run is stopped.
     * Once the user paused the computer, or asked for a pause, since its pauses counted [pauses],
     * its run is stopped as by a stop given as it opened ([StopCause.USER]), and given no command.
     * Both are looked at again as the command is handed over ([handedOver]).
     */
    private suspend fun started(
        command: String,
        options: TaskOptions,
        since: Int,
        pauses: Long?,
    ): RunStart {
        val number = ++runs
        runShown = number
        current.update { TaskView(origin = TaskOrigin.RUN, started = number, queued = it.queued, unsent = it.unsent) }
        val sentAfter = stops
        var problem = TaskProblem.UNEXPECTED
        val run = opened(options.copy(planned = false)) { problem = it }
        val session = showing.session
        if (run == null || session == null) {
            runShown = null
            current.update { TaskView(queued = it.queued, unsent = it.unsent) }
            return RunStart.Unavailable(problem)
        }
        val task = TrackedTask(run.id, session, commanded = true)
        task.ran(run)
        val withheld = { sentAfter != stops || pausedSince(pauses) }
        val input = UserInput(listOf(Part.Text(command))).takeUnless { withheld() }
        val cause =
            when (handedOver(task, run, input, since, withheld)) {
                HandOff.GIVEN -> null
                HandOff.WITHHELD -> StopCause.USER
                HandOff.CLOSED -> StopCause.SERVER_CLOSED
            }
        if (cause != null && showing.stopping !== run) {
            // Stopped before the lock is let go: once closed, nothing of the closed server's
            // reaches it (the closing's job waits for this stop, ShownTask.serverClosed); once
            // paused, as by the user's stop given as it opened. A stop given as it opened, or as
            // the command was handed over, stands.
            showing.stopping = run
            run.stop(cause)
        }
        // Not followed, its phase is told here: its run's stop (one given as it opened has taken
        // effect), or the one just given.
        if (cause == StopCause.SERVER_CLOSED) {
            task.unfollowed(run.phase.value as? Phase.Stopped ?: Phase.Stopped(StopCause.SERVER_CLOSED))
        }
        return RunStart.Started(task)
    }

    /** How [handedOver] went. */
    private enum class HandOff {
        /** Followed, and given its command. */
        GIVEN,

        /** Followed, and given no command: a stop came, or the user paused the computer or asked to. */
        WITHHELD,

        /** Neither followed nor given its command: the server closed, or started closing. */
        CLOSED,
    }

    /**
     * Follows [task], whose run [run] just opened, and gives [run] [input] (none when `null`)
     * unless it is [withheld] by then; does neither when the server that asked for it closed since
     * closing number [since] or started closing ([closing]). One decision with [closing]'s mark,
     * on any thread: the server starts closing either before it, or after [run] took [input]. Taken
     * on the controller's thread right before [run] takes [input], after [input] is counted
     * ([TaskView.handed]): a stop given, or a pause asked for ([ExternalTasks.pauseRequests], on any
     * thread), before it withholds [input] and takes the count back; one after it finds [input]
     * taken, as for any task the computer started.
     */
    private fun handedOver(
        task: TrackedTask,
        run: TaskRuntime,
        input: UserInput?,
        since: Int,
        withheld: () -> Boolean,
    ): HandOff {
        // Counted before the decision, as it is to be once the run took it; taken back below
        // when the server started closing, or the command was withheld, meanwhile.
        if (input != null) current.update { it.copy(handed = it.handed + 1) }
        val outcome =
            synchronized(handOff) {
                when {
                    closings != since || draining -> {
                        HandOff.CLOSED
                    }

                    else -> {
                        showing.track(task)
                        if (input == null || withheld()) {
                            HandOff.WITHHELD
                        } else {
                            run.followup(input)
                            HandOff.GIVEN
                        }
                    }
                }
            }
        if (input != null && outcome != HandOff.GIVEN) current.update { it.copy(handed = it.handed - 1) }
        return outcome
    }

    /**
     * The task [id] when the computer follows it ([run]'s, or the computer's tool task) and the chat
     * shows it; `null` for a task of the phone's own, once another task took the slot or the user
     * opened a new task, and once the server that served it closed ([serve]). A task [run] started
     * that is kept across a start anew for the same computer is still followed meanwhile, with no
     * server to find it by, until the next one is served for that computer; the user's stop from
     * the server's closing on ([stop]) makes it the phone's own, found no more. Called on any
     * thread.
     */
    override fun find(id: TaskId): TrackedTask? = showing.tracked.value?.takeIf { it.id == id }

    /**
     * The run that takes a command sent after stop number [sentAfter]: the current one, or the next
     * one opened; `null` when none opens (told to [problem]) or a stop came after the command.
     * Waits for a stop to take effect first. A task whose agent display was lost is forgotten
     * first, and a new one started; so is a computer's task, and task number [fromRun] that [run]
     * started, shown as the command was sent.
     */
    private suspend fun runtimeForCommand(
        sentAfter: Int,
        fromRun: Int?,
        problem: (TaskProblem) -> Unit,
    ): TaskRuntime? {
        val origin = current.value.origin
        if (!origin.takesCommands || (fromRun != null && fromRun == runShown)) {
            leave(pausing = origin == TaskOrigin.COMPUTER)
        }
        showing.stopping
            ?.takeIf { it === showing.runtime }
            ?.phase
            ?.first { it is Phase.Stopped }
        if (sentAfter != stops) return null
        if (displayLost) forget()
        val running = showing.runtime
        val target =
            if (running != null && running.phase.value !is Phase.Stopped) running else opened(problem = problem)
        return target?.takeIf { sentAfter == stops }
    }

    /**
     * Opens the task's next run (its first one, with [options], when there is no task) and shows
     * it; a stop that came meanwhile stops it, and this returns once it is [Phase.Stopped]. The run
     * is taken as the current one, and given that stop, as soon as it is open: before the view reads
     * its log. A start cancelled (by the user, or by a stop) opens nothing and shows no problem; the
     * commands sent meanwhile are dropped, when a stop cancelled it only those sent before the stop.
     * What else kept it from opening goes to [problem].
     */
    private suspend fun opened(
        options: TaskOptions = TaskOptions(),
        problem: (TaskProblem) -> Unit,
    ): TaskRuntime? {
        val known = showing.session
        opening = true
        current.update { it.copy(starting = true) }
        try {
            val next =
                guarded(problem) {
                    if (known != null) StartedTask(known, known.resume(scope)) else newTaskUnlessCancelled(options)
                }
            next?.let { showing.watch(it.session, it.runtime) }
            val cause = pendingStop
            if (next != null && cause != null) {
                showing.stopping = next.runtime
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
     * Closes [task] once [run], its last run, has stopped ([closeOnceStopped]), without waiting
     * here; a new task that is planned waits for it ([givingWay]).
     */
    private fun closeLater(
        task: TaskSession,
        run: TaskRuntime?,
    ) {
        givingWay = givingWay.filter { it.isActive } + scope.launch { closeOnceStopped(task, run) }
    }

    /**
     * A new task with [options] from the launcher, its questions before the start shown meanwhile;
     * `null` when its start was cancelled, by the user or by a stop. One that is planned
     * ([TaskOptions.planned]) first waits for the tasks that gave way to the computer to be closed
     * ([givingWay]), as the agent display one holds may be the only one there is; a stop ends that
     * wait too. No later start waits for the same closes again: after a stop, the next one is
     * planned with the display still held, so a close that never ends does not keep every command
     * from starting. A start waits also when it then asks for no agent display: where it runs is
     * chosen by the launcher, later.
     */
    private suspend fun newTaskUnlessCancelled(options: TaskOptions): StartedTask? {
        questions.begin()
        val shown =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                questions.current.collect { asked -> current.update { it.copy(question = asked) } }
            }
        try {
            if (options.planned) {
                val closing = givingWay
                givingWay = emptyList()
                questions.waitFor(closing)
            }
            return launcher.start(scope, options)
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
     * Leaves the task shown, for a command, a new task or one the computer starts, and forgets it
     * ([forget]), keeping the commands on their way. For the computer's tool task, first pauses
     * the computer when [pausing] (on the phone's behalf), stops the task's latest run (the latest
     * of the server before while none is served; one the server already ended is not stopped by
     * the pause) and waits until it is [Phase.Stopped].
     */
    private suspend fun leave(pausing: Boolean) {
        if (current.value.origin == TaskOrigin.COMPUTER) {
            val tasks = served
            if (pausing) tasks?.takeOver()
            val run = tasks?.latest?.value?.takeIf { it.id == showing.computer } ?: holding ?: showing.runtime
            if (run != null) {
                if (run.phase.value !is Phase.Stopped) run.stop(StopCause.USER)
                run.phase.first { it is Phase.Stopped }
            }
        }
        forget()
    }
}

private const val TAG = "PhoneAgentTask"

/** Closes [task] ([TaskSession.close]) once [run], its last run, has stopped; at once without one. */
private suspend fun closeOnceStopped(
    task: TaskSession,
    run: TaskRuntime?,
) {
    run?.phase?.first { it is Phase.Stopped }
    task.close()
}

/** [action]'s result, or `null` with the [problem] reported. Cancellation propagates. */
@Suppress("TooGenericExceptionCaught") // Any failure becomes a problem shown; only its class is logged.
internal suspend fun <T : Any> guarded(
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
    } catch (busy: SessionBusyException) {
        Log.i(TAG, "task log still written by the run before (${busy.javaClass.name})")
        problem(TaskProblem.STILL_SAVING)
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
