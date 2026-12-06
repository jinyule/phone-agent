package dev.phoneagent.app.task

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import java.io.IOException

/** What a task shows while a run of it is being opened, or its command is not yet in a turn. */
private val OPENING: Phase = Phase.Running(turn = 1, step = 1)

/**
 * A task the computer follows through the task-level tools: one it started (`task_run`,
 * [TaskController.run]) or the one its tool calls run in. It stands for task [id] alone, for good:
 * [phase], [log] and [cancel] are that task's, also once another one took the slot.
 *
 * Threading: [id], [phase], [log] and [cancel] may be used on any thread; [ran] and [follow] are
 * its controller's, on the controller's thread.
 *
 * @property id the task.
 * @property session the task's log and its next runs.
 * @param commanded whether a command opens its first turn, as for a task the computer started:
 *   until the log shows it taken, the run's phase (idle until then) is not the task's.
 * @param ender how the task ends, for the computer's tool task (through the server, which is not
 *   paused for it); `null` to stop its run instead.
 */
internal class TrackedTask(
    val id: TaskId,
    val session: TaskSession,
    private val commanded: Boolean,
    private val ender: (suspend () -> Unit)? = null,
) {
    private val runs = MutableStateFlow<TaskRuntime?>(null)
    private val shown = MutableStateFlow(OPENING)

    /**
     * Held while [shown] and [shownRun] change together, which never suspends: a stop is told with
     * the run it is of, not told apart by its object (a run's stop may equal the one before it, and
     * [shown] keeps the earlier of two equal values).
     */
    private val publishing = Any()

    /** The run whose phase [shown] holds; `null` while it holds none (a run being opened). */
    private var shownRun: TaskRuntime? = null

    /**
     * The task's phase across its runs: its current run's; [Phase.Running] while a run is being
     * opened, and, for a task a command opens, until its first turn took it.
     */
    val phase: StateFlow<Phase> = shown.asStateFlow()

    /** The task's log as written so far. Throws [IOException] when it cannot be read. */
    suspend fun log(): SessionLog = session.log()

    /**
     * Stops the task's current run as the user's stop would ([StopCause.USER]) and returns once
     * it is [Phase.Stopped], which [phase] then is: only this task's run, so a task that took the
     * slot since is left alone. The computer's tool task ends instead ([ender]); this returns once
     * it ended, [phase] then its latest run's [Phase.Stopped] when that run stopped. The stop told
     * is of the run that is the task's current one as it is told: one read of a run that a later
     * run has replaced meanwhile is not told, [phase] then the later run's, as its follower shows.
     */
    suspend fun cancel() {
        val end = ender
        if (end != null) {
            end()
            // Told at once, not once the follower gets to it, as below.
            val latest = runs.value
            latest
                ?.phase
                ?.value
                ?.takeIf { it is Phase.Stopped }
                ?.let { stopped -> show(latest, stopped) }
            return
        }
        val run = runs.value ?: return
        if (run.phase.value !is Phase.Stopped) run.stop(StopCause.USER)
        val stopped = run.phase.first { it is Phase.Stopped }
        // Told at once, not once the follower gets to it: a report read right after shows the stop.
        show(run, stopped)
    }

    /**
     * The task is not followed ([follow]) and its run [stopped]: [phase] is that stop for good,
     * not a run being opened.
     */
    fun unfollowed(stopped: Phase.Stopped) {
        show(runs.value, stopped)
    }

    /**
     * Shows [phase], of [run], unless [run] is no longer the current run: a phase read of a run
     * before it is not shown over the current one's (whose follower shows it).
     */
    private fun show(
        run: TaskRuntime?,
        phase: Phase,
    ) {
        synchronized(publishing) {
            if (runs.value !== run) return
            shownRun = run
            shown.value = phase
        }
    }

    /** [run] is the task's current run from now on. */
    fun ran(run: TaskRuntime) {
        runs.value = run
    }

    /**
     * Keeps [phase] up to date, from [view] while [tracked] holds this task (the one the chat
     * shows), until it no longer does and its run stopped (or it had none).
     */
    suspend fun follow(
        view: StateFlow<TaskView>,
        tracked: StateFlow<TrackedTask?>,
    ) {
        val phases = channelFlow { runs.collectLatest { run -> run?.phase?.collect { send(Unit) } ?: send(Unit) } }
        if (refresh(view, tracked)) return
        merge(view, tracked, phases).first { refresh(view, tracked) }
    }

    /** Shows the task's phase as it is now; `true` once it can no longer change. */
    private fun refresh(
        view: StateFlow<TaskView>,
        tracked: StateFlow<TrackedTask?>,
    ): Boolean {
        val current = tracked.value === this
        // The view before the run: a command the log shows taken has its run past idle already
        // (the loop sets Running before it records the command).
        val taken = (view.value.chat?.commands ?: 0) > 0
        val run = runs.value
        val phase = run?.phase?.value
        val next =
            when {
                phase == null -> OPENING
                phase !is Phase.Stopped && current && commanded && !taken -> OPENING
                else -> phase
            }
        // A stop told meanwhile ([cancel]) is not put back by a phase of the same run read before it:
        // kept while it is that run's (a run's stop is its last phase). Another run's stop (one
        // before it) is not kept.
        synchronized(publishing) {
            val kept = shown.value is Phase.Stopped && shownRun === run
            if (!kept) {
                shownRun = run
                shown.value = next
            }
        }
        return !current && (run == null || phase is Phase.Stopped)
    }
}

/** How [TaskController.run] went. */
internal sealed interface RunStart {
    /** The task started: [task]. */
    data class Started(
        val task: TrackedTask,
    ) : RunStart

    /** The slot is taken: a task in it has work, a command is on its way or a run is being opened. */
    data object Busy : RunStart

    /** The slot is taken by the computer's own tool task [task], still open. */
    data class ClientBusy(
        val task: TaskId,
    ) : RunStart

    /** No task could open, for [problem]. */
    data class Unavailable(
        val problem: TaskProblem,
    ) : RunStart
}
