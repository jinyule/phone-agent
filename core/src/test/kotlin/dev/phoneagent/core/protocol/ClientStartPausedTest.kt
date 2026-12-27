@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Tasks begun paused (`pausedAtStart`: the user paused the computer on the tasks of a server
 * before, and has not allowed it since): every call is refused as paused, `task_run` too, until
 * the user allows the computer again.
 */
class ClientStartPausedTest {
    private val texts = ClientTexts()
    private val read = FakeTool("test_read")

    /** [call]'s answer, which must be there without virtual time passing. */
    private suspend fun TestScope.answeredNow(call: ClientCall): ClientAnswer {
        val answer = async { call.answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    private fun ClientAnswer.result(): CallToolResult = assertInstanceOf(ClientAnswer.Result::class.java, this).result

    private fun CallToolResult.text(): String = content.joinToString("") { (it as ContentBlock.Text).text }

    @Test
    fun `begun paused, a call is answered paused and opens no task`() =
        runTest(timeout = 10.seconds) {
            val rig = ClientRig(this, listOf(read), pausedAtStart = true)
            assertTrue(rig.tasks.paused.value, "paused from the start")
            val answer = answeredNow(rig.tasks.submit(call("test_read"))).result()
            assertTrue(answer.isError)
            assertEquals(texts.paused, answer.text())
            assertEquals(0, rig.launches.size, "no task opened")
            assertTrue(read.calls.isEmpty())
            assertEquals(0L, rig.tasks.pauseRequests, "no pause asked for")
            assertFalse(rig.tasks.pausePending)
        }

    @Test
    fun `begun paused, the next call once allowed opens a task and runs`() =
        runTest(timeout = 10.seconds) {
            val rig = ClientRig(this, listOf(read), pausedAtStart = true)
            answeredNow(rig.tasks.submit(call("test_read")))
            rig.tasks.allow()
            assertFalse(rig.tasks.paused.value, "allowed")
            val answer = answeredNow(rig.tasks.submit(call("test_read", 2))).result()
            assertFalse(answer.isError)
            assertEquals(1, rig.launches.size)
            assertEquals(1, read.calls.size)
        }

    @Test
    fun `begun paused, task_run is refused as paused and starts nothing until allowed`() =
        runTest(timeout = 10.seconds) {
            val phone = FakePhone()
            phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Running(1, 1)))
            val client =
                ClientTasks(
                    launchingNothing("no tool task opens here"),
                    backgroundScope,
                    McpAudit(InMemoryStoragePort()),
                    pausedAtStart = true,
                )
            val calls = TaskCalls(phone, client, backgroundScope)
            val refused = answeredNow(calls.submit(run(2))).result()
            assertTrue(refused.isError)
            assertEquals(texts.paused, refused.text())
            assertTrue(phone.runs.isEmpty(), "nothing started")
            client.allow()
            assertFalse(answeredNow(calls.submit(run(3))).result().isError, "started once allowed")
            assertEquals(1, phone.runs.size)
        }

    private fun run(id: Long): McpOutcome.Call =
        McpOutcome.Call(
            JsonRpcId.Numeric(id),
            McpVersion.V2026_07_28,
            TaskTools.RUN,
            Json.parseToJsonElement("""{"prompt":"打开设置"}""").jsonObject,
            null,
            null,
        )
}
