package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionFormat
import dev.phoneagent.core.session.SessionHeader
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A phone whose tasks are fakes: [run] answers [outcome], [find] hands out the tasks made by [task]. */
internal class FakePhone : PhoneTasks {
    var outcome: TaskRunOutcome = TaskRunOutcome.Busy
    var gate: suspend () -> Unit = {}

    /** Told each id [find] is asked for, before it answers: may throw, as a phone that cannot tell would. */
    var onFind: (TaskId) -> Unit = {}
    val runs = mutableListOf<TaskRunRequest>()
    val found = mutableListOf<TaskId>()
    private val tasks = mutableMapOf<TaskId, FakeTask>()
    val cancels: Int get() = tasks.values.sumOf { it.cancels }

    fun task(
        id: String,
        phase: Phase,
    ): FakeTask = FakeTask(TaskId(id), MutableStateFlow(phase)).also { tasks[it.id] = it }

    /** [find] no longer hands out [id], as when the user opened a new task on the phone. */
    fun forget(id: String) {
        tasks.remove(TaskId(id))
    }

    override suspend fun run(request: TaskRunRequest): TaskRunOutcome {
        gate()
        runs += request
        return outcome
    }

    override fun find(id: TaskId): TaskHandle? {
        found += id
        onFind(id)
        return tasks[id]
    }
}

internal class FakeTask(
    override val id: TaskId,
    val phaseFlow: MutableStateFlow<Phase>,
) : TaskHandle {
    var cancels = 0
    var onLog: () -> Unit = {}

    /** Run at the start of each [log] read: may suspend, as a slow read would, or throw. */
    var logGate: suspend () -> Unit = {}

    /** Run at the start of each [cancel]: may suspend until the run stops, or throw. */
    var cancelGate: suspend () -> Unit = {}

    /** The records [log] gives. */
    var records: List<SessionRecord> = listOf(SessionRecord(1, 5, TurnStarted(1)))

    /** The task [log]'s header names: [id], unless a test makes it another task's log. */
    var logged: TaskId = id

    override val phase: StateFlow<Phase> get() = phaseFlow

    override suspend fun log(): SessionLog {
        logGate()
        onLog()
        return SessionLog(
            SessionHeader(
                version = SessionFormat.CURRENT_VERSION,
                sessionId = SessionId("s"),
                taskId = logged,
                createdAt = 0,
            ),
            records,
        )
    }

    override suspend fun cancel() {
        cancelGate()
        cancels += 1
        phaseFlow.value = Phase.Stopped(StopCause.USER)
    }
}
