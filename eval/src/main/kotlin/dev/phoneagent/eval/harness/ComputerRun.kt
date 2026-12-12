package dev.phoneagent.eval.harness

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.LoopEvent
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.ProductAssembly
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatModel
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.protocol.Implementation
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.eval.mcp.EVAL_CLIENT
import dev.phoneagent.eval.mcp.McpClient
import dev.phoneagent.eval.mcp.McpException
import dev.phoneagent.eval.mcp.TaskTools
import dev.phoneagent.eval.mcp.ended
import dev.phoneagent.eval.remote.RemoteRun
import dev.phoneagent.eval.remote.checkSameBuild
import dev.phoneagent.eval.remote.remoteSetup
import dev.phoneagent.eval.remote.remoteTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration

/** How the computer's turn of a mode A run ended. */
internal sealed interface ComputerEnd {
    /** The computer's turn ended for [reason], as the computer's own log records it. */
    data class Turn(
        val reason: TurnEndReason,
    ) : ComputerEnd

    /** The task ran out of its time, and the harness stopped the computer's turn. */
    data object TimedOut : ComputerEnd

    /** An exchange with the phone failed ([RemoteRun.failure]): the run does not count. */
    data class PhoneFailed(
        val failure: IOException,
    ) : ComputerEnd
}

/**
 * A mode A run: how it ended, and the phone's task its calls ran in with that task's report after
 * it was stopped; both `null` when the model called no phone tool.
 */
internal data class ComputerRunResult(
    val end: ComputerEnd,
    val phoneTask: TaskId?,
    val phoneReport: TaskReport?,
)

/** Stops the phone's task [taskId] of a mode A run and returns its report once it no longer runs. */
internal fun interface PhoneTaskStop {
    /** Stops [taskId]; an [McpException] when the phone cannot, or the task still runs after. */
    suspend fun stop(taskId: TaskId): TaskReport
}

/** [PhoneTaskStop] with `task_cancel`, then `task_status` to see that the task ended. */
internal fun TaskTools.stopper(): PhoneTaskStop =
    PhoneTaskStop { taskId ->
        cancel(taskId)
        val report = status(taskId)
        if (!report.ended) throw McpException("the phone's task $taskId still runs after task_cancel")
        report
    }

/**
 * Mode A: the computer runs core's loop with [model], and the phone tools are `tools/call`s to the
 * phone over [client]. One [run] is one task:
 *
 * 1. the phone must be this checkout's build ([checkSameBuild]), or [run] throws before anything
 *    else;
 * 2. the computer's task starts with the task's prompt, and [run] waits for its turn to end, for an
 *    exchange with the phone to fail, or for the task's time to run out, whichever comes first;
 * 3. the computer's task is stopped either way, which closes any call still waiting on the phone;
 * 4. the phone's task, if a call made one, is stopped with [phone].
 *
 * How the turn ended is read from the computer's log ([SessionStore]); the phone's log has a turn
 * of its own for each call and says nothing about this one. A rate limit or a quota is told to
 * [onLimit] (the batch stops) and fails the turn ([remoteSetup]).
 */
internal class ComputerRun(
    private val client: McpClient,
    private val phone: PhoneTaskStop,
    private val model: ChatModel,
    private val parts: ProductAssembly,
    private val waitForUserMs: Long,
    private val onLimit: (ModelError) -> Unit,
) {
    /** Runs [task] as the computer's task of [log], in [scope]. */
    suspend fun run(
        task: ComputerTask,
        log: RunLog,
        scope: CoroutineScope,
    ): ComputerRunResult {
        val built = parts.registry.tools
        checkSameBuild(built, client.discover(), client.tools())
        val remote = RemoteRun()
        val tools = remoteTools(built, client, remote, waitForUserMs)
        val setup = remoteSetup(log.taskId, log.files, model, parts, tools, task.steps, onLimit)
        val loop = AgentLoop.start(setup, log.session, TaskStarted(task.level, task.unattended), scope)
        val waited =
            try {
                awaitEnd(loop, remote, task.prompt, task.timeout)
            } finally {
                withContext(NonCancellable) {
                    loop.stop(StopCause.USER)
                    loop.phase.first { it is Phase.Stopped }
                }
            }
        val end = waited ?: ComputerEnd.Turn(turnEnd(log.files))
        val phoneTask = remote.phoneTask?.let(::TaskId)
        return ComputerRunResult(end, phoneTask, phoneTask?.let { phone.stop(it) })
    }

    /** `null` once the turn ended, else how the run ended without it. */
    private suspend fun awaitEnd(
        loop: AgentLoop,
        remote: RemoteRun,
        prompt: String,
        timeout: Duration,
    ): ComputerEnd? =
        coroutineScope {
            val turnEnded =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loop.events.filterIsInstance<LoopEvent.Recorded>().first { it.record.event is TurnEnded }
                }
            loop.followup(UserInput(listOf(Part.Text(prompt))))
            val end =
                withTimeoutOrNull(timeout) {
                    select<ComputerEnd?> {
                        turnEnded.onAwait { null }
                        remote.failure.onAwait { ComputerEnd.PhoneFailed(it) }
                    }
                } ?: ComputerEnd.TimedOut.takeUnless { turnEnded.isCompleted }
            turnEnded.cancel()
            end
        }

    /** How the computer's turn ended, from its log. */
    private suspend fun turnEnd(files: SessionFiles): TurnEndReason =
        SessionStore
            .read(files)
            .records
            .map { it.event }
            .filterIsInstance<TurnEnded>()
            .single()
            .reason
}

/**
 * What the harness tells the phone it is in the mode A run of the computer's task [taskId]: its own
 * name with that task's id, which the phone names in the task it opens for the run's calls
 * (`ClientTexts.openedFor`), at most `Implementation.MAX_LENGTH` characters.
 */
internal fun runClient(taskId: TaskId): Implementation =
    Implementation("${EVAL_CLIENT.name} ${taskId.value}", EVAL_CLIENT.version)

/** The computer's task and where its log goes. */
internal data class RunLog(
    val taskId: TaskId,
    val session: SessionId,
    val files: SessionFiles,
)

/**
 * What the computer runs: the user's [prompt] (its pages already on the fake server) at [level],
 * [unattended] or not, with at most [steps] steps in its turn and [timeout] of wall time.
 */
internal data class ComputerTask(
    val prompt: String,
    val level: SecurityLevel,
    val unattended: Boolean,
    val steps: Int,
    val timeout: Duration,
)
