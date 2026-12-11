package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.QuestionAsked
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionLog
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.session.mainRequests
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer

/**
 * What a computer learns of a task through the task-level tools: its state, how
 * its last turn ended, its final answer, counts and times. Never what the phone showed or did on
 * the way: no screen text or image, no tool result, argument or reason, no card, question or
 * handoff text, no reply of the user. The final answer is the task's product, what the computer
 * handed the task over for, so it is given, though it may quote the screen.
 *
 * One compact JSON object on the wire ([encode], [toJson]): every field below is always there,
 * `null` when it does not apply, but [timedOut], which only `task_wait` sets. [decode] reads one
 * back for a client.
 *
 * @property taskId the task.
 * @property state what the task is doing.
 * @property waitingFor what the user on the phone is asked for, while [state] is
 *   [State.WAITING_FOR_USER]; `null` otherwise, and when the log does not name the prompt.
 * @property stopCause why its run stopped, while [state] is [State.STOPPED]; else `null`.
 * @property turnEnd how its last turn ended; `null` while that turn is open, or before the first.
 * @property answer the last turn's final answer when it ended [TurnEndReason.COMPLETED] (the text of
 *   the reply that ended it: the last reply between its `turn/start` and its `turn/end`, `null` with
 *   none there), its summary when it ended [TurnEndReason.END_NOT_DONE]; else `null`.
 * @property steps the steps of the whole task (`step/start` records).
 * @property requests the main requests of the whole task, only those the log confirms, counted as
 *   the token statistics count them (`tokenStats`): each complete reply, each failed attempt, each
 *   reply cut short; a failed attempt and the prefix of it the loop wrote before it are one request.
 *   A request the log has no record of (cut before its first text, in flight when the process died)
 *   is not counted.
 * @property startedAt when the task's log was created, epoch milliseconds.
 * @property updatedAt when its last record was written, epoch milliseconds ([startedAt] for none).
 * @property timedOut `task_wait` only: whether the wait ended at its timeout, the task still running.
 */
@Serializable
public data class TaskReport(
    val taskId: TaskId,
    val state: State,
    val waitingFor: Waiting?,
    val stopCause: Stop?,
    val turnEnd: TurnEndReason?,
    val answer: String?,
    val steps: Int,
    val requests: Int,
    val startedAt: Long,
    val updatedAt: Long,
    val timedOut: Boolean? = null,
) {
    /** What the task is doing: its phase. */
    @Serializable
    public enum class State {
        /** `Phase.Running`: a turn works, or a run is being opened. */
        @SerialName("running")
        RUNNING,

        /** `Phase.Waiting`: the run waits for the user on the phone ([waitingFor]). */
        @SerialName("waiting_for_user")
        WAITING_FOR_USER,

        /** `Phase.Done`: the last turn ended with a final answer, or `end_not_done`. */
        @SerialName("done")
        DONE,

        /** `Phase.Idle`: nothing runs; the last turn, if any, ended without a final answer ([turnEnd]). */
        @SerialName("idle")
        IDLE,

        /** `Phase.Stopped`: the run was stopped ([stopCause]). */
        @SerialName("stopped")
        STOPPED,
    }

    /** What the user on the phone is asked for. */
    @Serializable
    public enum class Waiting {
        /** A confirmation (`approval/asked`). */
        @SerialName("confirm")
        CONFIRM,

        /** An answer to a question (`question/asked`). */
        @SerialName("question")
        QUESTION,

        /** A step handed to the user (`handoff/start`). */
        @SerialName("handoff")
        HANDOFF,

        /** Unlocking the phone. */
        @SerialName("unlock")
        UNLOCK,
    }

    /** Why a run stopped: its `StopCause`. */
    @Serializable
    public enum class Stop {
        /** `StopCause.USER`. */
        @SerialName("user")
        USER,

        /** `StopCause.SHUTDOWN`, and `StopCause.SERVER_CLOSED`: the server the task came through shut down. */
        @SerialName("shutdown")
        SHUTDOWN,

        /** `StopCause.LIMIT`. */
        @SerialName("limit")
        LIMIT,

        /** `StopCause.ERROR`. */
        @SerialName("error")
        ERROR,
    }

    /** The report as a JSON object: the structured content of a result. */
    public fun toJson(): JsonObject = WIRE.encodeToJsonElement(serializer<TaskReport>(), this).jsonObject

    /** The report as compact JSON text: the text content of a result. */
    public fun encode(): String = toJson().toString()

    /** Deriving and reading reports. */
    public companion object {
        /**
         * The report of the task whose log is [log] while its phase is [phase]. Read the phase
         * first, then the log: the loop records a prompt before it waits, and a turn's end before
         * it says so, so the log then holds at least what the phase tells.
         */
        public fun of(
            log: SessionLog,
            phase: Phase,
        ): TaskReport {
            val records = log.records
            val end = records.indexOfLast { it.event is TurnStarted || it.event is TurnEnded }
            val ended = records.getOrNull(end)?.event as? TurnEnded
            return TaskReport(
                taskId = log.header.taskId,
                state = stateOf(phase),
                waitingFor = (phase as? Phase.Waiting)?.let { waitingOf(it, records) },
                stopCause = (phase as? Phase.Stopped)?.let { stopOf(it.cause) },
                turnEnd = ended?.reason,
                answer = ended?.let { answerOf(it, turnBefore(records, end)) },
                steps = records.count { it.event is StepStarted },
                requests = mainRequests(records),
                startedAt = log.header.createdAt,
                updatedAt = records.lastOrNull()?.time ?: log.header.createdAt,
            )
        }

        /**
         * The report in [text], as [encode] writes it; fields it does not know are skipped. Throws
         * [IllegalArgumentException] (a `SerializationException`) when [text] is no report.
         */
        public fun decode(text: String): TaskReport = READER.decodeFromString(serializer<TaskReport>(), text)

        private fun stateOf(phase: Phase): State =
            when (phase) {
                is Phase.Running -> State.RUNNING
                is Phase.Waiting -> State.WAITING_FOR_USER
                Phase.Done -> State.DONE
                Phase.Idle -> State.IDLE
                is Phase.Stopped -> State.STOPPED
            }

        private fun waitingOf(
            phase: Phase.Waiting,
            records: List<SessionRecord>,
        ): Waiting? =
            when (phase.reason) {
                WaitReason.USER -> asked(records, phase.promptId)
                WaitReason.HANDOFF -> Waiting.HANDOFF
                WaitReason.LOCK -> Waiting.UNLOCK
            }

        /** Whether prompt [id] is a confirmation or a question, by its record; `null` without one. */
        private fun asked(
            records: List<SessionRecord>,
            id: PromptId?,
        ): Waiting? = records.asReversed().firstNotNullOfOrNull { askedBy(it.event, id) }

        private fun askedBy(
            event: SessionEvent,
            id: PromptId?,
        ): Waiting? =
            when {
                event is ApprovalAsked && event.promptId == id -> Waiting.CONFIRM
                event is QuestionAsked && event.promptId == id -> Waiting.QUESTION
                else -> null
            }

        private fun stopOf(cause: StopCause): Stop =
            when (cause) {
                StopCause.USER -> Stop.USER
                StopCause.SHUTDOWN, StopCause.SERVER_CLOSED -> Stop.SHUTDOWN
                StopCause.LIMIT -> Stop.LIMIT
                StopCause.ERROR -> Stop.ERROR
            }

        /** The records of the turn that ends at index [end]: those after its `turn/start`; none without one. */
        private fun turnBefore(
            records: List<SessionRecord>,
            end: Int,
        ): List<SessionRecord> {
            val start = records.subList(0, end).indexOfLast { it.event is TurnStarted }
            return if (start < 0) emptyList() else records.subList(start + 1, end)
        }

        /**
         * The answer of a turn that [ended], whose records are [turn]: its summary for END_NOT_DONE;
         * for COMPLETED, the text of the reply that ended it, the turn's last `assistant/message`;
         * nothing for any other end.
         */
        private fun answerOf(
            ended: TurnEnded,
            turn: List<SessionRecord>,
        ): String? =
            when (ended.reason) {
                TurnEndReason.END_NOT_DONE -> {
                    ended.detail
                }

                TurnEndReason.COMPLETED -> {
                    val reply = turn.lastOrNull { it.event is AssistantMessage }?.event as? AssistantMessage
                    reply?.let(::textOf)
                }

                TurnEndReason.MAX_TOKENS,
                TurnEndReason.PRE_STEP_REFUSED,
                TurnEndReason.LIMIT,
                TurnEndReason.STOPPED,
                TurnEndReason.FAILED,
                -> {
                    null
                }
            }
    }
}

/** The text parts of [reply], a line apart: no reasoning, no tool call. */
private fun textOf(reply: AssistantMessage): String =
    reply.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }

private val WIRE = Json
private val READER = Json { ignoreUnknownKeys = true }
