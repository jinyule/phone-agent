package dev.phoneagent.app.task

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the chat folds from a turn whose model request failed: one entry when the turn ended on it. */
class ChatModelFailureTest {
    private fun state(vararg events: SessionEvent): ChatState = ChatState.of(records(*events), Phase.Idle)

    private fun attempt(
        number: Int,
        kind: ModelErrorKind,
    ): AssistantAttempt = AssistantAttempt(number, kind, "$kind from the provider")

    private fun reply(text: String): AssistantMessage =
        AssistantMessage(2, ProviderId("p"), ModelId("m"), listOf(Part.Text(text)), StopReason.END_TURN)

    /** A reply with a tool call and no text, as most of a task's steps get. */
    private fun toolCall(): AssistantMessage =
        AssistantMessage(
            2,
            ProviderId("p"),
            ModelId("m"),
            listOf(Part.ToolCall(ToolCallId("call-1"), "phone_tap", "{}")),
            StopReason.TOOL_USE,
        )

    /** A turn of [command] whose single step ran [events] and ended [outcome], the turn [reason]. */
    private fun turn(
        outcome: StepOutcome,
        reason: TurnEndReason,
        vararg events: SessionEvent,
    ): Array<SessionEvent> =
        arrayOf(
            TaskStarted(SecurityLevel.STANDARD, unattended = false),
            TurnStarted(1),
            command("open settings"),
            StepStarted(1, 1),
            *events,
            StepEnded(1, 1, outcome),
            TurnEnded(1, reason, "the last error"),
        )

    @Test
    fun everyKindThatEndsTheTurnShowsOneFailure() {
        val wrong =
            ModelErrorKind.entries.mapNotNull { kind ->
                val chat = state(*turn(StepOutcome.FAILED, TurnEndReason.FAILED, attempt(1, kind)))
                val expected = listOf(ChatEntry.UserText("open settings"), ChatEntry.ModelFailed(kind))
                if (chat.entries == expected) null else "$kind: ${chat.entries}"
            }

        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun theFailureShownIsTheLastAttemptsAfterTheRetries() {
        val chat =
            state(
                *turn(
                    StepOutcome.FAILED,
                    TurnEndReason.FAILED,
                    attempt(1, ModelErrorKind.OVERLOADED),
                    RequestRetry(2, 500, ModelErrorKind.OVERLOADED),
                    attempt(2, ModelErrorKind.RATE_LIMITED),
                ),
            )

        assertEquals(ChatEntry.ModelFailed(ModelErrorKind.RATE_LIMITED), chat.entries.last())
        assertEquals(1, chat.entries.count { it is ChatEntry.ModelFailed })
        assertNull(chat.failedAttempt)
        assertFalse(chat.retrying)
    }

    @Test
    fun aRetryThatSucceedsShowsNoFailure() {
        val chat =
            state(
                *turn(
                    StepOutcome.COMPLETED,
                    TurnEndReason.COMPLETED,
                    attempt(1, ModelErrorKind.RATE_LIMITED),
                    RequestRetry(2, 500, ModelErrorKind.RATE_LIMITED),
                    reply("Done."),
                ),
            )

        assertEquals(listOf(ChatEntry.UserText("open settings"), ChatEntry.AssistantText("Done.")), chat.entries)
    }

    @Test
    fun aStopDuringTheRetryWaitShowsOnlyTheStop() {
        val chat =
            state(
                *turn(
                    StepOutcome.CANCELLED,
                    TurnEndReason.STOPPED,
                    attempt(1, ModelErrorKind.NETWORK),
                    RequestRetry(2, 500, ModelErrorKind.NETWORK),
                ),
                TaskStopped(StopCause.USER),
            )

        assertEquals(listOf(ChatEntry.UserText("open settings"), ChatEntry.Stopped(StopCause.USER)), chat.entries)
        assertFalse(chat.retrying)
    }

    @Test
    fun aTurnThatFailedWithoutAFailedAttemptShowsNoModelFailure() {
        val noAttempt = state(*turn(StepOutcome.FAILED, TurnEndReason.FAILED))
        // The retry was decided; the turn then failed on something else (a flush, an interceptor).
        val retried =
            state(
                *turn(
                    StepOutcome.FAILED,
                    TurnEndReason.FAILED,
                    attempt(1, ModelErrorKind.SERVER),
                    RequestRetry(2, 500, ModelErrorKind.SERVER),
                ),
            )

        assertEquals(listOf(ChatEntry.UserText("open settings")), noAttempt.entries)
        assertEquals(listOf(ChatEntry.UserText("open settings")), retried.entries)
    }

    @Test
    fun aFailedAttemptCountsOnlyForTheTurnItIsIn() {
        val chat =
            state(
                *turn(StepOutcome.FAILED, TurnEndReason.LIMIT, attempt(1, ModelErrorKind.AUTH)),
                TurnStarted(2),
                TurnEnded(2, TurnEndReason.FAILED, "flush failed"),
            )

        assertEquals(listOf(ChatEntry.UserText("open settings")), chat.entries)
        assertNull(chat.failedAttempt)
    }

    @Test
    fun theRetryIsWaitedForFromTheRetryUntilTheNextAttemptEnds() {
        val head =
            arrayOf(
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                TurnStarted(1),
                command("open settings"),
                StepStarted(1, 1),
                attempt(1, ModelErrorKind.OVERLOADED),
            )
        val retry = RequestRetry(2, 500, ModelErrorKind.OVERLOADED)

        assertFalse(state(*head).retrying)
        assertTrue(state(*head, retry).retrying)
        assertFalse("another failure", state(*head, retry, attempt(2, ModelErrorKind.OVERLOADED)).retrying)
        assertFalse("a reply", state(*head, retry, reply("Done.")).retrying)
        assertFalse("a reply of only a tool call", state(*head, retry, toolCall()).retrying)
        assertFalse("the turn's end", state(*head, retry, TurnEnded(1, TurnEndReason.STOPPED)).retrying)
    }

    /** Pruning and reasoning recovery retry at once: the retry is said until the next attempt ends all the same. */
    @Test
    fun aRetryWithNoWaitIsWaitedForUntilTheNextAttemptEnds() {
        val retried =
            arrayOf(
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                TurnStarted(1),
                command("open settings"),
                StepStarted(1, 1),
                attempt(1, ModelErrorKind.CONTEXT_OVERFLOW),
                RequestRetry(2, 0, ModelErrorKind.CONTEXT_OVERFLOW),
            )

        assertTrue(state(*retried).retrying)
        assertFalse(state(*retried, toolCall()).retrying)
    }

    @Test
    fun aSavedLogReopenedShowsItsFailureAndNothingTheProviderSaid() {
        val log =
            """
            {"format":"phoneagent.session","version":1,"sessionId":"session-1","taskId":"task-1","createdAt":1000}
            {"seq":1,"time":10,"type":"task/start","data":{"level":"STANDARD","unattended":false}}
            {"seq":2,"time":20,"type":"turn/start","data":{"turn":1}}
            {"seq":3,"time":30,"type":"user/message","data":{"kind":"USER","parts":[{"type":"text","text":"open settings"}],"source":null}}
            {"seq":4,"time":40,"type":"step/start","data":{"turn":1,"step":1}}
            {"seq":5,"time":50,"type":"assistant/attempt","ignorable":true,"data":{"attempt":1,"error":"AUTH","message":"authentication failed: SECRET-BODY","httpStatus":null,"retryAfterMs":null,"diagnostic":{"status":401,"body":"ERROR_OBJECT","code":"invalid_api_key","requestId":"req_SECRET"}}}
            {"seq":6,"time":60,"type":"step/end","data":{"turn":1,"step":1,"outcome":"FAILED"}}
            {"seq":7,"time":70,"type":"turn/end","data":{"turn":1,"reason":"FAILED","detail":"authentication failed: SECRET-BODY"}}

            """.trimIndent()
        val read = SessionCodec().read(log.toByteArray())

        val chat = ChatState.of(read.records, Phase.Idle).through(read.lastSeq)

        assertEquals(
            listOf(ChatEntry.UserText("open settings"), ChatEntry.ModelFailed(ModelErrorKind.AUTH)),
            chat.entries,
        )
        assertFalse(chat.toString(), "SECRET" in chat.toString())
    }
}
