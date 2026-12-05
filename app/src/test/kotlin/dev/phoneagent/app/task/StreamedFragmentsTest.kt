package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.LoopEvent
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Delta
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val BACKSLASH = "\\"

// A synthetic request secret, its first letter written as a JSON unicode escape: only lenient
// decoding of the whole arguments shows it, so the adapters pass the fragment on before they
// find it.
private const val ESCAPED_KEY = "${BACKSLASH}u0070review-key-not-real-1"

private val CALL = ToolCallId("call-1")

/** One fragment of every kind, the arguments carrying the escaped secret. */
private val FRAGMENTS =
    listOf(
        Delta.Text("checking the weather"),
        Delta.Reasoning("the user asked for the weather"),
        Delta.ToolCallStarted(CALL, "get_weather"),
        Delta.ToolCallArgs(CALL, """{"city":"$ESCAPED_KEY"}"""),
    )

private fun streamed(delta: Delta) = LoopEvent.Streamed(turn = 1, step = 1, attempt = 1, delta = delta)

/**
 * The app shows no streamed fragment ([LoopEvent.Streamed]): the chat is folded from the log
 * alone. This is what keeps an argument preview off the screen when it carries a request secret
 * that only lenient decoding recognizes: the adapters pass such a fragment on as it arrives and
 * find the secret only once the call's arguments are whole, then fail the attempt with an error
 * that discards what it streamed (model-layer §2). A view that starts showing streamed fragments
 * must first withdraw an attempt's fragments when it fails that way, with tests in the same
 * change; these tests then fail.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class StreamedFragmentsTest {
    private val task = FakeTask()

    @Test
    fun theChatStateTakesNoStreamedFragment() {
        val chat = ChatState.of(records(TurnStarted(1), command("weather")), Phase.Running(1, 1))
        for (delta in FRAGMENTS) {
            assertSame(delta.toString(), chat, chat.on(streamed(delta)))
        }
    }

    @Test
    fun theTaskViewStaysAsItWasWhileFragmentsStream() =
        runTest {
            val tasks = TaskController(backgroundScope) { _, _ -> task.started }
            tasks.send("weather")
            runCurrent()
            task.append(TurnStarted(1))
            task.append(command("weather"))
            task.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            val shown = tasks.view.value
            val reads = task.reads

            for (delta in FRAGMENTS) {
                assertTrue("event buffer has room", task.run.events.tryEmit(streamed(delta)))
                runCurrent()
                assertSame(delta.toString(), shown, tasks.view.value)
            }
            assertEquals("no fragment starts a log read", reads, task.reads)

            val reply =
                AssistantMessage(1, ProviderId("p"), ModelId("m"), listOf(Part.Text("sunny")), StopReason.END_TURN)
            task.append(reply)
            runCurrent()
            assertEquals(
                listOf(ChatEntry.UserText("weather"), ChatEntry.AssistantText("sunny")),
                tasks.view.value.chat
                    ?.entries,
            )
        }
}
