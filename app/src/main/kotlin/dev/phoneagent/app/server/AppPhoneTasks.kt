package dev.phoneagent.app.server

import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskProblem
import dev.phoneagent.app.task.TrackedTask
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskHandle
import dev.phoneagent.core.protocol.TaskRunOutcome
import dev.phoneagent.core.protocol.TaskRunRequest
import dev.phoneagent.core.session.SessionLog
import kotlinx.coroutines.flow.StateFlow

/**
 * The phone's tasks as the task-level tools reach them, over the app's task slot [slot]:
 * - `task_run` starts a task like the chat's ([SharedTaskSlot.run]), unattended when the computer
 *   asks for it or when [unattended] says so as the call comes (the server's confirmation
 *   setting), its turns no longer than the computer asks;
 * - the computer follows only the tasks it started that the chat still shows, by their id
 *   ([SharedTaskSlot.find]).
 */
internal class AppPhoneTasks(
    private val slot: SharedTaskSlot,
    private val unattended: () -> Boolean,
) : PhoneTasks {
    override suspend fun run(request: TaskRunRequest): TaskRunOutcome {
        val options = TaskOptions(unattended = request.unattended || unattended(), maxSteps = request.maxSteps)
        return when (val start = slot.run(request.prompt, options)) {
            is RunStart.Started -> TaskRunOutcome.Started(Handle(start.task))
            RunStart.Busy -> TaskRunOutcome.Busy
            is RunStart.ClientBusy -> TaskRunOutcome.ClientBusy(start.task)
            is RunStart.Unavailable -> TaskRunOutcome.Unavailable(reasonOf(start.problem))
        }
    }

    override fun find(id: TaskId): TaskHandle? = slot.find(id)?.let(::Handle)
}

/** [task] as the computer follows it. */
private class Handle(
    private val task: TrackedTask,
) : TaskHandle {
    override val id: TaskId get() = task.id

    override val phase: StateFlow<Phase> get() = task.phase

    override suspend fun log(): SessionLog = task.log()

    override suspend fun cancel(): Unit = task.cancel()
}

private fun reasonOf(problem: TaskProblem): TaskRunOutcome.Unavailable.Reason =
    when (problem) {
        TaskProblem.NO_MODEL -> TaskRunOutcome.Unavailable.Reason.NO_MODEL

        TaskProblem.KEY_MISSING -> TaskRunOutcome.Unavailable.Reason.KEY_MISSING

        TaskProblem.STORAGE -> TaskRunOutcome.Unavailable.Reason.STORAGE

        // A task the computer starts is a new task, whose log no run before still writes.
        TaskProblem.STILL_SAVING -> TaskRunOutcome.Unavailable.Reason.UNEXPECTED

        TaskProblem.UNEXPECTED -> TaskRunOutcome.Unavailable.Reason.UNEXPECTED

        // A task the computer starts runs on the main display, which is never lost; were a start
        // to fail for it, that is nothing the computer can act on.
        TaskProblem.DISPLAY_LOST -> TaskRunOutcome.Unavailable.Reason.UNEXPECTED

        // While the user signs in the slot is taken, so the computer is told it is busy instead.
        TaskProblem.SIGNING_IN -> TaskRunOutcome.Unavailable.Reason.UNEXPECTED

        // Both are the user's to settle by signing in.
        TaskProblem.SIGN_IN_NEEDED, TaskProblem.PLAN_DISABLED -> TaskRunOutcome.Unavailable.Reason.SIGN_IN_NEEDED

        TaskProblem.SIGN_IN_UNREADABLE -> TaskRunOutcome.Unavailable.Reason.UNEXPECTED
    }
