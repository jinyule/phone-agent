package dev.phoneagent.app.debug

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.ApprovalAsked
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowBinder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** The shell's answers go to the app's task through the controller, as the chat's would, and only well-formed ones. */
@RunWith(AndroidJUnit4::class)
class DebugTaskAnswerTest {
    private val rig = DebugTaskRig()
    private val prompt = PromptId("prompt-1")

    @Before
    fun waitOnACard() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        rig.start()
        val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.SPEND, "pay")
        rig.waitOn(ApprovalAsked(prompt, card, EXPIRES), prompt)
    }

    @After
    fun resetCaller() {
        ShadowBinder.reset()
    }

    @Test
    fun everyReplyGoesToTheTaskAsItIs() {
        val outcomes =
            listOf(
                """{"id":"prompt-1","reply":"approve"}""",
                """{"id":"prompt-1","reply":"reject"}""",
                """{"id":"prompt-1","reply":"answer","text":"M, please"}""",
                """{"id":"prompt-1","reply":"decline"}""",
                """{"id":"prompt-1","reply":"done"}""",
            ).map(rig::answer)
        assertEquals(List(REPLIES) { "answered" }, outcomes)
        assertEquals(
            listOf(
                UserReply.Approve,
                UserReply.Reject,
                UserReply.Answer("M, please"),
                UserReply.Decline,
                UserReply.HandoffDone,
            ).map { prompt to it },
            rig.task.run.answers,
        )
    }

    @Test
    fun aReplyTheTaskDoesNotTakeIsClosed() {
        rig.task.run.answerTaken = false
        assertEquals("closed", rig.answer("""{"id":"prompt-2","reply":"approve"}"""))
        assertEquals(listOf(PromptId("prompt-2") to UserReply.Approve), rig.task.run.answers)
    }

    @Test
    fun withNoTaskNothingIsAnswered() {
        val idle = DebugTaskRig()
        assertEquals("closed", idle.answer("""{"id":"prompt-1","reply":"approve"}"""))
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), idle.task.run.answers)
    }

    @Test
    fun brokenRequestsAnswerNothing() {
        val longest = """{"id":"prompt-1","reply":"answer","text":""}"""
        val padding = "x".repeat(AnswerRequest.MAX_REQUEST_CHARS - longest.length + 1)
        val outcomes =
            listOf(
                null,
                "",
                "{ not json",
                """{"id":"prompt-1"}""",
                """{"id":"prompt-1","reply":"maybe"}""",
                """{"id":" ","reply":"approve"}""",
                """{"id":"prompt-1","reply":"approve","text":"yes"}""",
                """{"id":"prompt-1","reply":"decline","text":"no"}""",
                """{"id":"prompt-1","reply":"answer"}""",
                """{"id":"prompt-1","reply":"answer","text":" "}""",
                """{"id":"prompt-1","reply":"approve","by":"shell"}""",
                """{"id":"prompt-1","reply":"answer","text":"$padding"}""",
            ).map(rig::answer)
        assertEquals(List(outcomes.size) { "broken" }, outcomes)
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), rig.task.run.answers)

        val atTheLimit = """{"id":"prompt-1","reply":"answer","text":"${padding.drop(1)}"}"""
        assertEquals(AnswerRequest.MAX_REQUEST_CHARS, atTheLimit.length)
        assertEquals("answered", rig.answer(atTheLimit))
    }

    /** The provider is called on a binder thread; the controller is only ever touched on the main thread. */
    @Test
    fun anAnswerFromAnotherThreadIsMadeOnTheMainThread() {
        val outcome = AtomicReference<String?>()
        val caller = thread(name = "binder") { outcome.set(rig.answer("""{"id":"prompt-1","reply":"approve"}""")) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DebugTaskRig.READ_SECONDS)
        while (caller.isAlive && System.nanoTime() < deadline) {
            rig.idle()
            caller.join(DebugTaskRig.POLL_MILLIS)
        }
        assertEquals("answered", outcome.get())
        assertEquals(listOf(Looper.getMainLooper().thread), rig.task.run.answerThreads)
    }

    private companion object {
        const val EXPIRES = 100L
        const val REPLIES = 5
    }
}
