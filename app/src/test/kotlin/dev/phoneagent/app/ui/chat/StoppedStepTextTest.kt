package dev.phoneagent.app.ui.chat

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.ChatEntry
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.PRODUCT_CARDS
import dev.phoneagent.app.task.call
import dev.phoneagent.app.task.records
import dev.phoneagent.core.agent.LoopTexts
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.session.HandoffEnded
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.PromptWithdrawn
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * What the chat says of a call the task was stopped on, folded from its log: whether the log has
 * its `tool/started` tells a call that never ran from one that may have taken effect, as the
 * model is told; whether a hand-off started for it was still open tells whether its app stayed
 * with the user.
 */
@RunWith(AndroidJUnit4::class)
class StoppedStepTextTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val texts = LoopTexts()
    private val tap = call("call-1", "phone_tap", "ref" to "e3")
    private val laterTap = call("call-2", "phone_tap", "ref" to "e4")
    private val observe = call("call-1", "phone_observe")
    private val handToUser = call("call-1", "hand_to_user", "kind" to "login")
    private val handOff = PromptId("prompt-1")
    private val stoppedBefore = ToolResult.failure(ToolStatus.CANCELLED, texts.stoppedBeforeRun)
    private val stoppedWhile =
        ToolResult.failure(ToolStatus.CANCELLED, texts.stoppedWhileRunning + texts.mayHaveTakenEffect)

    /** The words on the step of [call], stopped with or without its `tool/started`. */
    private fun stoppedText(
        call: ToolCall,
        started: Boolean,
    ): String {
        val stop = if (started) stoppedWhile else stoppedBefore
        val events =
            listOfNotNull<SessionEvent>(
                ToolCallRecorded(call),
                ToolStarted(call.id, 1).takeIf { started },
                ToolResultRecorded(call.id, call.name, stop),
            )
        return stepTexts(*events.toTypedArray()).single()
    }

    /** The words on each step folded from [events], in order. */
    private fun stepTexts(vararg events: SessionEvent): List<String> =
        ChatState
            .of(records(*events), Phase.Idle, PRODUCT_CARDS)
            .entries
            .filterIsInstance<ChatEntry.Step>()
            .map { context.getString(stepStateText(it)) }

    @Test
    fun aChangeStoppedBeforeItStartedSaysItDidNotRun() {
        // Stopped while it waited for the user's approval: no `tool/started`, so it never ran.
        assertEquals("Did not run", stoppedText(tap, started = false))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun inChineseAChangeStoppedBeforeItStartedSaysItDidNotRun() {
        assertEquals("没有执行", stoppedText(tap, started = false))
    }

    @Test
    fun aChangeStoppedAfterItStartedIsUncertain() {
        assertEquals("Result uncertain, it may have taken effect", stoppedText(tap, started = true))
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun inChineseAChangeStoppedAfterItStartedIsUncertain() {
        assertEquals("结果不确定，可能已经生效", stoppedText(tap, started = true))
    }

    @Test
    fun aStoppedReadDidNotSucceedWhetherItStartedOrNot() {
        assertEquals("Did not succeed", stoppedText(observe, started = false))
        assertEquals("Did not succeed", stoppedText(observe, started = true))
    }

    @Test
    fun aCallStoppedBeforeItStartedDidNotRunThoughAnEarlierOneRan() {
        val shown =
            stepTexts(
                ToolCallRecorded(tap),
                ToolStarted(tap.id, 1),
                ToolResultRecorded(tap.id, tap.name, ToolResult.ok("done")),
                ToolCallRecorded(laterTap),
                ToolResultRecorded(laterTap.id, laterTap.name, stoppedBefore),
            )
        assertEquals(listOf("Done", "Did not run"), shown)
    }

    @Test
    fun aCallThatNeverStartedDidNotRunThoughALaterOneStartedBeforeTheStop() {
        val shown =
            stepTexts(
                ToolCallRecorded(tap),
                ToolCallRecorded(laterTap),
                ToolStarted(laterTap.id, 1),
                ToolResultRecorded(laterTap.id, laterTap.name, stoppedWhile),
                ToolResultRecorded(tap.id, tap.name, stoppedBefore),
            )
        assertEquals(listOf("Did not run", "Result uncertain, it may have taken effect"), shown)
    }

    /**
     * The words on the step of [call] and where they say its app is, stopped after a hand-off started
     * for it: still open (the stop withdraws its prompt, no `handoff/end`), or ended with [ended].
     * hand_to_user runs to hand off; a call the policy handed off never started.
     */
    private fun stoppedAfterHandOff(
        call: ToolCall,
        ended: HandoffResult?,
    ): String {
        val ran = call.name == handToUser.name
        val events =
            listOfNotNull(
                ToolCallRecorded(call),
                ToolStarted(call.id, 1).takeIf { ran },
                HandoffStarted(handOff, HandoffKind.LOGIN, "log in", call.id),
                ended?.let { HandoffEnded(handOff, it) } ?: PromptWithdrawn(handOff),
                ToolResultRecorded(call.id, call.name, if (ran) stoppedWhile else stoppedBefore),
            )
        val step =
            ChatState
                .of(records(*events.toTypedArray()), Phase.Idle, PRODUCT_CARDS)
                .entries
                .filterIsInstance<ChatEntry.Step>()
                .single()
        val place = step.place?.let { context.getString(placeText(it)) }
        return "${context.getString(stepStateText(step))} | $place"
    }

    @Test
    fun aCallStoppedWhileThePolicyHadHandedItOffDidNotRunAndLeftTheAppWithTheUser() {
        assertEquals(
            "Did not run | Stopped during the hand-over: the app stays with you.",
            stoppedAfterHandOff(tap, ended = null),
        )
    }

    @Test
    fun aCallStoppedAfterThePolicysHandOffEndedWithTheAppTakenBackDidNotRun() {
        assertEquals("Did not run | null", stoppedAfterHandOff(tap, HandoffResult.DONE))
    }

    @Test
    fun aCallStoppedAfterThePolicysHandOffEndedWithoutTheAppTakenBackSaysItIsWithTheUser() {
        assertEquals(
            "Did not run | The app is on your screen now.",
            stoppedAfterHandOff(tap, HandoffResult.NOT_TAKEN_BACK),
        )
    }

    @Test
    fun aHandToUserStoppedDuringItsHandOffLeftTheAppWithTheUser() {
        assertEquals(
            "Result uncertain, it may have taken effect | Stopped during the hand-over: the app stays with you.",
            stoppedAfterHandOff(handToUser, ended = null),
        )
    }

    @Test
    fun aHandToUserStoppedAfterItsHandOffEndedWithTheAppTakenBackSaysNothingOfThePlace() {
        assertEquals(
            "Result uncertain, it may have taken effect | null",
            stoppedAfterHandOff(handToUser, HandoffResult.DONE),
        )
    }

    @Test
    fun aHandToUserStoppedAfterItsHandOffEndedWithoutTheAppTakenBackSaysItIsWithTheUser() {
        assertEquals(
            "Result uncertain, it may have taken effect | The app is on your screen now.",
            stoppedAfterHandOff(handToUser, HandoffResult.NOT_TAKEN_BACK),
        )
    }
}
