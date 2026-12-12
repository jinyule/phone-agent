package dev.phoneagent.app.debug

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.StopCause
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
                """{"task":"task-1","id":"prompt-1","reply":"approve"}""",
                """{"task":"task-1","id":"prompt-1","reply":"reject"}""",
                """{"task":"task-1","id":"prompt-1","reply":"answer","text":"M, please"}""",
                """{"task":"task-1","id":"prompt-1","reply":"decline"}""",
                """{"task":"task-1","id":"prompt-1","reply":"done"}""",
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
        assertEquals("closed", rig.answer("""{"task":"task-1","id":"prompt-2","reply":"approve"}"""))
        assertEquals(listOf(PromptId("prompt-2") to UserReply.Approve), rig.task.run.answers)
    }

    @Test
    fun aPromptOfAnotherTaskWithTheSameIdIsClosed() {
        assertEquals("closed", rig.answer("""{"task":"task-0","id":"prompt-1","reply":"approve"}"""))
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), rig.task.run.answers)
    }

    @Test
    fun aTaskThatChangedBetweenTheReadAndTheAnswerIsClosed() {
        val read = rig.read("prompt")
        assertTrue(read, read.startsWith("""{"task":"task-1","prompt":{"kind":"confirm","id":"prompt-1""""))
        rig.task.run.phase.value = Phase.Stopped(StopCause.USER)
        rig.idle()
        val second = FakeTask(id = TaskId("task-2"))
        rig.next = second
        rig.tasks.newTask()
        rig.idle()
        rig.tasks.send("b")
        rig.idle()
        rig.waitOn(
            second,
            ApprovalAsked(prompt, ConfirmCard(ToolCallId("call-9"), ConfirmReason.SPEND, "pay"), EXPIRES),
            prompt,
        )
        assertEquals("closed", rig.answer("""{"task":"task-1","id":"prompt-1","reply":"approve"}"""))
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), rig.task.run.answers)
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), second.run.answers)
        assertEquals("answered", rig.answer("""{"task":"task-2","id":"prompt-1","reply":"approve"}"""))
        assertEquals(listOf(prompt to UserReply.Approve), second.run.answers)
    }

    @Test
    fun withNoTaskNothingIsAnswered() {
        val idle = DebugTaskRig()
        assertEquals("closed", idle.answer("""{"task":"task-1","id":"prompt-1","reply":"approve"}"""))
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), idle.task.run.answers)
    }

    @Test
    fun brokenRequestsAnswerNothing() {
        val longest = """{"task":"task-1","id":"prompt-1","reply":"answer","text":""}"""
        val padding = "x".repeat(AnswerRequest.MAX_REQUEST_CHARS - longest.length + 1)
        val outcomes =
            listOf(
                null,
                "",
                "{ not json",
                """{"task":"task-1","id":"prompt-1"}""",
                """{"task":"task-1","id":"prompt-1","reply":"maybe"}""",
                """{"task":"task-1","id":" ","reply":"approve"}""",
                """{"task":"task-1","id":"prompt-1","reply":"approve","text":"yes"}""",
                """{"task":"task-1","id":"prompt-1","reply":"decline","text":"no"}""",
                """{"task":"task-1","id":"prompt-1","reply":"answer"}""",
                """{"task":"task-1","id":"prompt-1","reply":"answer","text":" "}""",
                """{"task":"task-1","id":"prompt-1","reply":"approve","by":"shell"}""",
                """{"id":"prompt-1","reply":"approve"}""",
                """{"task":" ","id":"prompt-1","reply":"approve"}""",
                """{"task":"task-1","id":"prompt-1","reply":"answer","text":"$padding"}""",
            ).map(rig::answer)
        assertEquals(List(outcomes.size) { "broken" }, outcomes)
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), rig.task.run.answers)

        val atTheLimit = """{"task":"task-1","id":"prompt-1","reply":"answer","text":"${padding.drop(1)}"}"""
        assertEquals(AnswerRequest.MAX_REQUEST_CHARS, atTheLimit.length)
        assertEquals("answered", rig.answer(atTheLimit))
    }

    /** The provider is called on a binder thread; the controller is only ever touched on the main thread. */
    @Test
    fun anAnswerFromAnotherThreadIsMadeOnTheMainThread() {
        val outcome = AtomicReference<String?>()
        val caller =
            thread(
                name = "binder",
            ) { outcome.set(rig.answer("""{"task":"task-1","id":"prompt-1","reply":"approve"}""")) }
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
