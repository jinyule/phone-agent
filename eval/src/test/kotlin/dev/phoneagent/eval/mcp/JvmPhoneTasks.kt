package dev.phoneagent.eval.mcp

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.PhoneTasks
import dev.phoneagent.core.protocol.TaskHandle
import dev.phoneagent.core.protocol.TaskRunOutcome
import dev.phoneagent.core.protocol.TaskRunRequest
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The phone's tasks behind a [JvmPhone]'s task-level tools: `task_run` starts task `run-<n>`,
 * running, whose log holds [records]; a test moves its [phase] on. [runs] are the requests, in order.
 */
internal class JvmPhoneTasks : PhoneTasks {
    val runs = mutableListOf<TaskRunRequest>()
    private val tasks = mutableMapOf<TaskId, Task>()

    /** The records each task's log holds. */
    var records: List<SessionRecord> = emptyList()

    /** Task `run-<n>`'s phase (from 1). */
    fun phase(n: Int): MutableStateFlow<Phase> = tasks.getValue(TaskId("run-$n")).phases

    override suspend fun run(request: TaskRunRequest): TaskRunOutcome {
        runs += request
        val task = Task(TaskId("run-${runs.size}"))
        tasks[task.id] = task
        return TaskRunOutcome.Started(task)
    }

    override fun find(id: TaskId): TaskHandle? = tasks[id]

    private inner class Task(
        override val id: TaskId,
    ) : TaskHandle {
        val phases = MutableStateFlow<Phase>(Phase.Running(turn = 1, step = 1))

        override val phase: StateFlow<Phase> get() = phases

        override suspend fun log(): SessionLog =
            SessionLog(
                SessionHeader(
                    version = SessionFormat.CURRENT_VERSION,
                    sessionId = SessionId("s-${id.value}"),
                    taskId = id,
                    createdAt = 1000,
                ),
                records,
            )

        override suspend fun cancel() {
            phases.value = Phase.Stopped(StopCause.USER)
        }
    }
}
