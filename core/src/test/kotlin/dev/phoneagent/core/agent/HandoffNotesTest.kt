package dev.phoneagent.core.agent

import dev.phoneagent.core.agent.LogRecords.log
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffMoved
import dev.phoneagent.core.session.HandoffPlace.AGENT
import dev.phoneagent.core.session.HandoffPlace.UNKNOWN
import dev.phoneagent.core.session.HandoffPlace.USER
import dev.phoneagent.core.session.HandoffStarted
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * [notTakenBackNote]: where the app is by the last `handoff/moved` of the call's last handoff, when
 * that ended NOT_TAKEN_BACK.
 */
class HandoffNotesTest {
    private val texts = LoopTexts()
    private val c1 = ToolCallId("c1")
    private val c2 = ToolCallId("c2")
    private val p1 = PromptId("prompt-1")
    private val p2 = PromptId("prompt-2")

    private fun started(
        prompt: PromptId,
        call: ToolCallId,
    ) = HandoffStarted(prompt, HandoffKind.LOGIN, "请登录", call)

    private fun notTakenBack(prompt: PromptId) =
        HandoffEnded(prompt, HandoffResult.NOT_TAKEN_BACK, "take back failed: java.io.IOException")

    @Test
    fun `the last move says USER - the app is with the user`() {
        val records =
            log(
                started(p1, c1),
                HandoffMoved(p1, USER),
                HandoffMoved(p1, UNKNOWN),
                HandoffMoved(p1, USER),
                notTakenBack(p1),
            )
        assertEquals(texts.leftWithUser, notTakenBackNote(records, c1, texts))
    }

    @Test
    fun `the last move says UNKNOWN - where the app is is unknown, though the first said USER`() {
        val records = log(started(p1, c1), HandoffMoved(p1, USER), HandoffMoved(p1, UNKNOWN), notTakenBack(p1))
        assertEquals(texts.placeUnknown, notTakenBackNote(records, c1, texts))
    }

    @Test
    fun `no move recorded - where the app is is unknown`() {
        assertEquals(texts.placeUnknown, notTakenBackNote(log(started(p1, c1), notTakenBack(p1)), c1, texts))
    }

    @Test
    fun `only the moves of the call's own prompt count`() {
        val records =
            log(
                started(p1, c1),
                HandoffMoved(p1, USER),
                HandoffMoved(p1, UNKNOWN),
                notTakenBack(p1),
                started(p2, c2),
                HandoffMoved(p2, USER),
            )
        assertEquals(texts.placeUnknown, notTakenBackNote(records, c1, texts))
    }

    @Test
    fun `no note for another end, another call's handoff, or none`() {
        val done =
            log(started(p1, c1), HandoffMoved(p1, USER), HandoffMoved(p1, AGENT), HandoffEnded(p1, HandoffResult.DONE))
        assertNull(notTakenBackNote(done, c1, texts))
        val other = log(started(p1, c2), HandoffMoved(p1, USER), notTakenBack(p1))
        assertNull(notTakenBackNote(other, c1, texts))
        val noCall = log(HandoffStarted(p1, HandoffKind.LOGIN, "请登录"), HandoffMoved(p1, USER), notTakenBack(p1))
        assertNull(notTakenBackNote(noCall, c1, texts), "a handoff recorded without a call")
        assertNull(notTakenBackNote(log(), c1, texts))
        val open = log(started(p1, c1), HandoffMoved(p1, USER))
        assertNull(notTakenBackNote(open, c1, texts), "not ended yet")
    }

    @Test
    fun `the call's last handoff decides`() {
        val records =
            log(
                started(p1, c1),
                HandoffMoved(p1, USER),
                notTakenBack(p1),
                started(p2, c1),
                HandoffEnded(p2, HandoffResult.DONE),
            )
        assertNull(notTakenBackNote(records, c1, texts))
    }
}
