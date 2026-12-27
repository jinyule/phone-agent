package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.tool.ToolArguments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A task-level refusal as the audit file names it: `task/` and the name of its [TaskTexts] field.
 */
internal enum class TaskRefusal(
    override val key: String,
) : AuditKey {
    BUSY("task/busy"),
    CLIENT_BUSY("task/clientBusy"),
    NO_TASK("task/noTask"),
    INVALID_ARGS("task/invalidArgs"),
    NO_MODEL("task/noModel"),
    KEY_MISSING("task/keyMissing"),
    SIGN_IN_NEEDED("task/signInNeeded"),
    STORAGE("task/storage"),
    UNEXPECTED("task/unexpected"),
}

/**
 * Answers the task-level calls ([TaskTools]) from the phone's tasks ([phone]), never as
 * steps of the computer's tool task: of [client], the server's tasks of the computer's tool calls,
 * only its settings, pause, texts and audit file are used. Each call's work runs in [scope] from
 * [submit] on, so a client that gives up a `task_run` or `task_cancel` only stops waiting for it:
 * one under way is not cut in half. Giving up a `task_status` or `task_wait`, which only read, ends
 * its work too: nobody waits for what it would read. Closing the server cancels [scope], and with it
 * what still runs.
 *
 * - Arguments are checked against the tool's schema ([TaskTools.listed] for the client's
 *   [ClientConfig]) first.
 * - `task_run`: refused while the server is paused ([ClientTasks.paused]: the user stopped the
 *   computer) or a pause was asked for ([ClientTasks.pausePending]), else
 *   [PhoneTasks.run]; started, it is answered with the task's report. A task that started but whose
 *   report cannot be read is an internal error too (below), so the computer learns no task id: it
 *   can neither follow nor cancel that task.
 * - `task_status`, `task_wait`, `task_cancel` take only a task [PhoneTasks.find] gives, so only one
 *   the computer started and the phone still has; they are answered with its report once
 *   [TaskHandle.cancel] returned, or the wait ended: the task no longer [Phase.Running] (done,
 *   idle, stopped, or waiting for the user), or `timeoutMs` passed (`timedOut`). [PhoneTasks.find]
 *   is asked again then, before the report is read: a task it no longer gives (the user opened a
 *   new task while the call waited) is answered as one it never gave ([TaskTexts.noTask]). A
 *   handle it gives for another task than the one named, then or before (an implementation that
 *   breaks its contract), is an internal error; the first time, nothing of either task is read or
 *   stopped.
 * - A report is one JSON object, the call's structured content, and its text content serialized.
 *   Its phase is read before its log ([TaskReport.of]), and once more after it: a phase that changed
 *   meanwhile (the user's follow-up opened a turn, say) is reported with the log read again after
 *   it. Only once, so the phase may still change during that second read. A log of another task
 *   than the handle's (a handle that breaks its contract) is an internal error: nothing of that log
 *   is sent.
 * - A phone that fails the call, [PhoneTasks.find], [TaskHandle.cancel] or [TaskHandle.log]
 *   throwing an [IOException], gets an internal error too, with nothing of the failure: there is no
 *   report, since nothing else may stand in for it, and nothing reaches the server's scope.
 * - A refusal ([TaskTexts], [ClientTexts.paused]) is an error result with its fixed text, sent only
 *   once its line is in the client's audit file, else an internal error. Its line names the task only for
 *   [TaskRunOutcome.ClientBusy], whose id the refusal gives; never the call's arguments.
 */
internal class TaskCalls(
    private val phone: PhoneTasks,
    private val client: ClientTasks,
    private val scope: CoroutineScope,
    private val texts: TaskTexts = TaskTexts(),
) {
    private val schemas = TaskTools.listed(client.config).associate { it.def.name to it.def.parameters }

    /** [call], one of the [TaskTools], under way. */
    fun submit(call: McpOutcome.Call): ClientCall {
        val work = scope.async { answered(call) }
        return TaskCall(work, readOnly = call.tool in READ_ONLY)
    }

    /** [answer], or an internal error when the phone failed it. */
    private suspend fun answered(call: McpOutcome.Call): ClientAnswer =
        try {
            answer(call)
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // The phone could not find, stop or read the task: no report, and its message may name files.
            INTERNAL
        }

    private suspend fun answer(call: McpOutcome.Call): ClientAnswer {
        val args = call.arguments
        if (ToolArguments.problems(schemas.getValue(call.tool), args).isNotEmpty()) {
            return refuse(call, TaskRefusal.INVALID_ARGS, texts.invalidArgs)
        }
        return when (call.tool) {
            TaskTools.RUN -> run(call, args)
            TaskTools.WAIT -> handled(call, args) { wait(it, args) }
            TaskTools.CANCEL -> handled(call, args) { cancel(it) }
            else -> handled(call, args) { null }
        }
    }

    private suspend fun run(
        call: McpOutcome.Call,
        args: JsonObject,
    ): ClientAnswer {
        if (client.pausePending || client.paused.value) return refuse(call, RefusalText.PAUSED, client.texts.paused)
        val request =
            TaskRunRequest(
                (args.getValue("prompt") as JsonPrimitive).content,
                (args["unattended"] as JsonPrimitive?)?.content == "true",
                number(args, "maxSteps")?.intValueExact(),
            )
        return when (val outcome = phone.run(request)) {
            is TaskRunOutcome.Started -> {
                report(outcome.handle, timedOut = null)
            }

            TaskRunOutcome.Busy -> {
                refuse(call, TaskRefusal.BUSY, texts.busy)
            }

            is TaskRunOutcome.ClientBusy -> {
                refuse(call, TaskRefusal.CLIENT_BUSY, texts.clientBusyFor(outcome.taskId), outcome.taskId)
            }

            is TaskRunOutcome.Unavailable -> {
                unavailable(call, outcome.reason)
            }
        }
    }

    /**
     * The report of the task the call names once [act] is done, with the `timedOut` it gives; or
     * [TaskTexts.noTask] when the computer may not follow that task. [PhoneTasks.find] must give it
     * both before [act] and after, since [act] may take long (a wait, a stop), and the user may open
     * a new task on the phone meanwhile. A handle [PhoneTasks.find] gives for another task than the
     * one named is an internal error: before [act], nothing of either task is read or stopped.
     */
    private suspend fun handled(
        call: McpOutcome.Call,
        args: JsonObject,
        act: suspend (TaskHandle) -> Boolean?,
    ): ClientAnswer {
        val id = taskIdOf((args.getValue("taskId") as JsonPrimitive).content)
        val handle = id?.let(phone::find)
        return when {
            id == null || handle == null -> refuse(call, TaskRefusal.NO_TASK, texts.noTask)
            handle.id != id -> INTERNAL
            else -> followed(call, id, handle, act(handle))
        }
    }

    /** [handle]'s report, with [timedOut], when [PhoneTasks.find] still gives task [id]; asked again for [id]. */
    private suspend fun followed(
        call: McpOutcome.Call,
        id: TaskId,
        handle: TaskHandle,
        timedOut: Boolean?,
    ): ClientAnswer {
        val again = phone.find(id)
        return when {
            again == null -> refuse(call, TaskRefusal.NO_TASK, texts.noTask)
            again.id != id -> INTERNAL
            else -> report(handle, timedOut)
        }
    }

    /**
     * Waits until [handle] no longer runs, at most `timeoutMs`; whether that time passed first.
     * `timeoutMs` bounds only this wait: the find and the report after it ([followed]) are not in it.
     */
    private suspend fun wait(
        handle: TaskHandle,
        args: JsonObject,
    ): Boolean {
        val timeoutMs = number(args, "timeoutMs")?.longValueExact() ?: TaskTools.defaultWaitMs(client.config)
        return withTimeoutOrNull(timeoutMs) { handle.phase.first { it !is Phase.Running } } == null
    }

    /** Stops [handle]; a stop has no `timedOut`. */
    private suspend fun cancel(handle: TaskHandle): Boolean? {
        handle.cancel()
        return null
    }

    /**
     * The report of [handle]: its phase, then its log, which must be the log of task [TaskHandle.id];
     * a phase that changed while the log was read, with the log read once more.
     */
    private suspend fun report(
        handle: TaskHandle,
        timedOut: Boolean?,
    ): ClientAnswer {
        val first = handle.phase.value
        val firstLog = handle.log()
        val phase = handle.phase.value
        val log = if (phase == first) firstLog else handle.log()
        // Another task's log: the handle broke its contract, and nothing of that log is sent.
        val own = log.header.taskId == handle.id
        return if (own) reported(TaskReport.of(log, phase).copy(timedOut = timedOut)) else INTERNAL
    }

    /** [text], refused as [key], once its line (naming [task]) is in the audit file; else an internal error. */
    private suspend fun refuse(
        call: McpOutcome.Call,
        key: AuditKey,
        text: String,
        task: TaskId? = null,
    ): ClientAnswer =
        if (client.audit.refused(call, key, task)) {
            ClientAnswer.Result(CallToolResult(listOf(ContentBlock.Text(text)), isError = true, NO_META))
        } else {
            INTERNAL
        }

    private suspend fun unavailable(
        call: McpOutcome.Call,
        reason: TaskRunOutcome.Unavailable.Reason,
    ): ClientAnswer =
        when (reason) {
            TaskRunOutcome.Unavailable.Reason.NO_MODEL -> {
                refuse(call, TaskRefusal.NO_MODEL, texts.noModel)
            }

            TaskRunOutcome.Unavailable.Reason.KEY_MISSING -> {
                refuse(call, TaskRefusal.KEY_MISSING, texts.keyMissing)
            }

            TaskRunOutcome.Unavailable.Reason.SIGN_IN_NEEDED -> {
                refuse(call, TaskRefusal.SIGN_IN_NEEDED, texts.signInNeeded)
            }

            TaskRunOutcome.Unavailable.Reason.STORAGE -> {
                refuse(call, TaskRefusal.STORAGE, texts.storage)
            }

            TaskRunOutcome.Unavailable.Reason.UNEXPECTED -> {
                refuse(call, TaskRefusal.UNEXPECTED, texts.unexpected)
            }
        }
}

/**
 * A task-level call whose [work] runs on its own: [answer] waits for it, [cancel] (the client gave
 * up) ends that wait with [ClientAnswer.GivenUp], and the work too when the call only reads
 * ([readOnly]); else the work goes on. The answer is given once: asked again, it is an internal
 * error.
 */
private class TaskCall(
    private val work: Deferred<ClientAnswer>,
    private val readOnly: Boolean,
) : ClientCall {
    private val gaveUp = CompletableDeferred<Unit>()
    private val given = AtomicBoolean(false)

    /** Task-level calls send no progress: they never wait on the phone's user themselves. */
    override val waitingFor: WaitReason? get() = null

    override suspend fun answer(): ClientAnswer {
        val answer =
            select {
                gaveUp.onAwait { ClientAnswer.GivenUp }
                work.onAwait { it }
            }
        return if (answer == ClientAnswer.GivenUp || given.compareAndSet(false, true)) answer else INTERNAL
    }

    override suspend fun cancel() {
        gaveUp.complete(Unit)
        if (readOnly) work.cancel()
    }
}

/** [report] as the call's result: its JSON object, and that object as text. */
private fun reported(report: TaskReport): ClientAnswer {
    val json = report.toJson()
    return ClientAnswer.Result(
        CallToolResult(listOf(ContentBlock.Text(json.toString())), isError = false, NO_META, json),
    )
}

/** The task id [value] names, or `null` when it is no task id (blank, too long, control characters). */
private fun taskIdOf(value: String): TaskId? =
    try {
        TaskId(value)
    } catch (
        @Suppress("SwallowedException") invalid: IllegalArgumentException,
    ) {
        // No task has such an id: the call is answered as for an unknown task.
        null
    }

/** The number at [key] of checked arguments, exactly as written (`1.0` and `1e3` are integers too). */
private fun number(
    args: JsonObject,
    key: String,
): BigDecimal? = (args[key] as JsonPrimitive?)?.let { BigDecimal(it.content) }

/** The task-level tools that only read: given up, their work ends ([TaskCall]). */
private val READ_ONLY = setOf(TaskTools.STATUS, TaskTools.WAIT)
private val NO_META = JsonObject(emptyMap())
private val INTERNAL = ClientAnswer.Failed(JsonRpcError(JsonRpcError.INTERNAL_ERROR, "Internal error"))
