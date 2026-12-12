package dev.phoneagent.app.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.ApprovalAsked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowBinder

/**
 * The shell reads and answers the prompt of a task the computer drives as it would the chat's: one
 * the computer's tool calls run in, and one it started (`task_run`).
 */
@OptIn(ExperimentalCoroutinesApi::class) // getCompleted
@RunWith(AndroidJUnit4::class)
class DebugTaskOriginsTest {
    private val rig = DebugTaskRig()
    private val external = FakeExternal()
    private val prompt = PromptId("prompt-1")
    private val card = ConfirmCard(ToolCallId("call-1"), ConfirmReason.SPEND, "pay")
    private val main = CoroutineScope(Dispatchers.Main.immediate)

    @Before
    fun serveTheComputer() {
        ShadowBinder.setCallingUid(DebugModelConfigProvider.SHELL_UID)
        rig.tasks.serve(external)
        rig.idle()
    }

    @After
    fun resetCaller() {
        ShadowBinder.reset()
    }

    @Test
    fun theComputersToolTaskIsReadAndAnswered() {
        val computer = FakeTask(id = TaskId("pc-1"))
        val claim = main.async { rig.tasks.claimForClient(TaskId("pc-1"), computer) }
        rig.idle()
        assertTrue(claim.getCompleted())
        external.latest.value = computer.run
        rig.idle()
        assertEquals(TaskOrigin.COMPUTER, rig.tasks.view.value.origin)
        computer.append(ApprovalAsked(prompt, card, EXPIRES), silently = true)
        computer.run.phase.value = Phase.Waiting(WaitReason.USER, prompt)
        rig.idle()

        assertEquals(shown("pc-1"), rig.read("prompt"))
        assertEquals("answered", rig.answer("""{"task":"pc-1","id":"prompt-1","reply":"approve"}"""))
        assertEquals(listOf(prompt to UserReply.Approve), computer.run.answers)
    }

    @Test
    fun aTaskTheComputerStartedIsReadAndAnswered() {
        val started = main.async { rig.tasks.run("pay for it", TaskOptions(unattended = false)) }
        rig.idle()
        assertTrue(started.getCompleted() is RunStart.Started)
        assertEquals(TaskOrigin.RUN, rig.tasks.view.value.origin)
        rig.waitOn(ApprovalAsked(prompt, card, EXPIRES), prompt)

        assertEquals(shown("task-1"), rig.read("prompt"))
        assertEquals("answered", rig.answer("""{"task":"task-1","id":"prompt-1","reply":"reject"}"""))
        assertEquals(listOf(prompt to UserReply.Reject), rig.task.run.answers)
    }

    private companion object {
        const val EXPIRES = 100L

        /** What `content read` of the prompt prints while [task] waits on the card. */
        fun shown(task: String): String =
            """{"task":"$task","prompt":{"kind":"confirm","id":"prompt-1","card":{"callId":"call-1",""" +
                """"reason":"SPEND","action":"pay"}}}""" + "\n"
    }
}
