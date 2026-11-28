@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/** The task-level calls while the phone's task changes under them, the phone fails, or the client gives up. */
class TaskCallsMeanwhileTest {
    private val texts = TaskTexts()
    private val storage = InMemoryStoragePort()
    private val audit = McpAudit(storage)
    private val phone = FakePhone()

    private fun TestScope.calls(
        config: ClientConfig = ClientConfig(),
        scope: CoroutineScope = backgroundScope,
        tasks: PhoneTasks = phone,
    ): TaskCalls {
        val client = ClientTasks(ClientLauncher { error("no tool task opens here") }, backgroundScope, audit, config)
        return TaskCalls(tasks, client, scope)
    }

    /** [call]'s answer, which must come without virtual time passing. */
    private suspend fun TestScope.answeredNow(
        calls: TaskCalls,
        call: McpOutcome.Call,
    ): ClientAnswer {
        val answer = async { calls.submit(call).answer() }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    /** [answeredNow], with an [IOException] the answer throws failing the test as an assertion. */
    private suspend fun TestScope.answeredSafely(
        calls: TaskCalls,
        call: McpOutcome.Call,
    ): ClientAnswer {
        val answer =
            async {
                try {
                    calls.submit(call).answer()
                } catch (thrown: IOException) {
                    throw AssertionError("the answer threw", thrown)
                }
            }
        runCurrent()
        assertTrue(answer.isCompleted, "answered without waiting")
        return answer.await()
    }

    @Test
    fun `a wait whose task the phone replaced meanwhile answers no task, reading neither task's log`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            var reads = 0
            task.onLog = { reads += 1 }
            val calls = calls()
            val answer =
                async { calls.submit(call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":10000}""", 3)).answer() }
            runCurrent()
            phone.forget("t1")
            phone.task("t2", Phase.Running(1, 1)).onLog = { reads += 1 }
            task.phaseFlow.value = Phase.Stopped(StopCause.USER)
            runCurrent()
            assertTrue(answer.isCompleted, "the wait ended with the old task's run")
            assertRefused(texts.noTask, answer.await())
            assertEquals(0, reads)
            assertEquals(listOf(line(3, "task_wait", "task/noTask", null)), auditLines())
        }

    @Test
    fun `a wait that times out after the phone dropped its task answers no task`() =
        runTest {
            phone.task("t1", Phase.Running(1, 1))
            val answer =
                async { calls().submit(call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":10000}""")).answer() }
            runCurrent()
            phone.forget("t1")
            advanceTimeBy(10_000)
            runCurrent()
            assertRefused(texts.noTask, answer.await())
        }

    @Test
    fun `a cancel whose task the phone dropped while it stopped answers no task`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            task.cancelGate = { phone.forget("t1") }
            assertRefused(texts.noTask, answeredNow(calls(), call(TaskTools.CANCEL, """{"taskId":"t1"}""")))
            assertEquals(1, task.cancels, "the stop asked for was made")
        }

    @Test
    fun `a handle whose log is another task's is an internal error, with nothing of that log`() =
        runTest {
            val task = phone.task("t1", Phase.Done)
            task.logged = TaskId("t2")
            phone.outcome = TaskRunOutcome.Started(task)
            val calls = calls()
            val asked =
                listOf(
                    call(TaskTools.RUN, """{"prompt":"a"}"""),
                    status("t1"),
                    call(TaskTools.WAIT, """{"taskId":"t1"}"""),
                    call(TaskTools.CANCEL, """{"taskId":"t1"}"""),
                )
            for (call in asked) {
                val answer = answeredNow(calls, call)
                assertEquals(ClientAnswer.Failed(JsonRpcError(INTERNAL_ERROR, "Internal error")), answer, call.tool)
            }
        }

    @Test
    fun `a handle for another task than the one named is an internal error - that task is neither read nor stopped`() =
        runTest {
            val other = phone.task("other", Phase.Running(1, 1))
            var reads = 0
            other.onLog = { reads += 1 }
            for (tool in listOf(TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL)) {
                val misdirected = Misdirecting(phone, other, from = 1)
                val answer = answeredNow(calls(tasks = misdirected), call(tool, """{"taskId":"t1"}"""))
                assertEquals(ClientAnswer.Failed(JsonRpcError(INTERNAL_ERROR, "Internal error")), answer, tool)
                assertEquals(listOf(TaskId("t1")), misdirected.asked, tool)
            }
            assertEquals(0, reads, "the other task's log")
            assertEquals(0, other.cancels, "the other task stopped")
            assertEquals(Phase.Running(1, 1), other.phaseFlow.value)
            assertNull(storage.files[AUDIT_PATH.value], "nothing audited")
        }

    @Test
    fun `a handle for another task on the second find is an internal error, with neither task's report`() =
        runTest {
            val task = phone.task("t1", Phase.Done)
            val other = phone.task("other", Phase.Done)
            var reads = 0
            task.onLog = { reads += 1 }
            other.onLog = { reads += 1 }
            for (tool in listOf(TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL)) {
                val misdirected = Misdirecting(phone, other, from = 2)
                val answer = answeredNow(calls(tasks = misdirected), call(tool, """{"taskId":"t1"}"""))
                assertEquals(ClientAnswer.Failed(JsonRpcError(INTERNAL_ERROR, "Internal error")), answer, tool)
                assertEquals(listOf(TaskId("t1"), TaskId("t1")), misdirected.asked, "asked again for the task named")
            }
            assertEquals(0, reads)
            assertEquals(1, task.cancels, "task_cancel stopped the task it named, before the second find")
            assertEquals(0, other.cancels)
        }

    @Test
    fun `a task_wait given up stops waiting - no log read at its timeout, nothing left running`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            var reads = 0
            task.onLog = { reads += 1 }
            val listening =
                CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
            val calls = calls(ClientConfig(maxWaitMs = 300_000), listening)
            val given = List(3) { calls.submit(call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":300000}""")) }
            runCurrent()
            assertEquals(3, task.phaseFlow.subscriptionCount.value, "each call waits")
            for (call in given) call.cancel()
            runCurrent()
            for (call in given) assertEquals(ClientAnswer.GivenUp, call.answer())
            assertEquals(
                0,
                listening.coroutineContext.job.children
                    .count { it.isActive },
                "nothing left running",
            )
            assertEquals(0, task.phaseFlow.subscriptionCount.value)
            advanceTimeBy(300_000)
            runCurrent()
            assertEquals(0, reads)
            assertEquals(0, task.cancels)
        }

    @Test
    fun `a task_status given up while its log is read stops reading`() =
        runTest {
            val task = phone.task("t1", Phase.Done)
            val reading = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<Unit>()
            task.logGate = {
                reading.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    ended.complete(Unit)
                }
            }
            val call = calls().submit(status("t1"))
            runCurrent()
            assertTrue(reading.isCompleted)
            call.cancel()
            runCurrent()
            assertEquals(ClientAnswer.GivenUp, call.answer())
            assertTrue(ended.isCompleted, "the read was cancelled")
        }

    @Test
    fun `a task_cancel given up still stops the task`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            val go = CompletableDeferred<Unit>()
            task.cancelGate = { go.await() }
            val call = calls().submit(call(TaskTools.CANCEL, """{"taskId":"t1"}"""))
            runCurrent()
            call.cancel()
            runCurrent()
            assertEquals(ClientAnswer.GivenUp, call.answer())
            go.complete(Unit)
            runCurrent()
            assertEquals(1, task.cancels)
            assertEquals(Phase.Stopped(StopCause.USER), task.phaseFlow.value)
        }

    @Test
    fun `a task_cancel given up whose stop then fails leaves the task running`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            val go = CompletableDeferred<Unit>()
            var tried = false
            task.cancelGate = {
                go.await()
                tried = true
                throw IOException("stop not recorded")
            }
            val call = calls().submit(call(TaskTools.CANCEL, """{"taskId":"t1"}"""))
            runCurrent()
            call.cancel()
            runCurrent()
            assertEquals(ClientAnswer.GivenUp, call.answer())
            go.complete(Unit)
            runCurrent()
            assertTrue(tried, "the stop was still tried once the client gave up")
            assertEquals(0, task.cancels)
            assertEquals(Phase.Running(1, 1), task.phaseFlow.value, "the task still runs")
        }

    @Test
    fun `a phone that cannot find or stop the task answers an internal error, with nothing of the failure`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            task.cancelGate = { throw IOException("/data/secret/stop") }
            val calls = calls()
            val internal = ClientAnswer.Failed(JsonRpcError(INTERNAL_ERROR, "Internal error"))
            assertEquals(internal, answeredSafely(calls, call(TaskTools.CANCEL, """{"taskId":"t1"}""")), "stop")
            task.phaseFlow.value = Phase.Done
            var finds = 0
            phone.onFind = { if (++finds == 2) throw IOException("/data/secret/find") }
            assertEquals(
                internal,
                answeredSafely(calls, call(TaskTools.WAIT, """{"taskId":"t1"}""")),
                "the second find",
            )
            phone.onFind = { throw IOException("/data/secret/find") }
            for (tool in listOf(TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL)) {
                assertEquals(internal, answeredSafely(calls, call(tool, """{"taskId":"t1"}""")), tool)
            }
        }

    @Test
    fun `a phase that changed while the log was read is read again, with the log, once`() =
        runTest {
            val task = phone.task("t1", Phase.Done)
            task.records =
                listOf(SessionRecord(1, 5, TurnStarted(1)), SessionRecord(2, 6, TurnEnded(1, TurnEndReason.COMPLETED)))
            var reads = 0
            task.onLog = {
                reads += 1
                if (reads == 1) {
                    task.records += SessionRecord(3, 7, TurnStarted(2))
                    task.phaseFlow.value = Phase.Running(2, 1)
                }
            }
            val report = TaskReport.decode(text(answeredNow(calls(), status("t1"))))
            assertEquals(TaskReport.State.RUNNING, report.state, "the follow-up's turn runs")
            assertNull(report.turnEnd)
            assertEquals(2, reads)
            task.onLog = {
                reads += 1
                task.phaseFlow.value = Phase.Running(3, reads)
            }
            reads = 0
            answeredNow(calls(), status("t1"))
            assertEquals(2, reads, "read again once, however often the phase changes")
        }

    private fun assertRefused(
        expected: String,
        answer: ClientAnswer,
    ) {
        assertTrue((answer as ClientAnswer.Result).result.isError)
        assertEquals(expected, text(answer))
        assertNull(answer.result.structuredContent)
    }

    private fun auditLines(): List<JsonObject> =
        storage.text(AUDIT_PATH.value).lines().filter { it.isNotEmpty() }.map {
            Json
                .parseToJsonElement(it)
                .jsonObject
                .filterKeys { key -> key != "time" }
                .let(::JsonObject)
        }

    /** The line an audited refusal writes, without its time. */
    private fun line(
        id: Long,
        tool: String,
        key: String,
        task: String?,
    ): JsonObject =
        buildJsonObject {
            put("id", id)
            put("tool", tool)
            put("text", key)
            put("taskId", task)
        }

    private companion object {
        const val INTERNAL_ERROR = -32603

        fun call(
            tool: String,
            arguments: String,
            id: Long = 1,
        ): McpOutcome.Call =
            McpOutcome.Call(
                JsonRpcId.Numeric(id),
                McpVersion.V2026_07_28,
                tool,
                Json.parseToJsonElement(arguments).jsonObject,
                null,
                null,
            )

        fun status(taskId: String): McpOutcome.Call = call(TaskTools.STATUS, """{"taskId":"$taskId"}""")

        /** The text of [answer], a result. */
        fun text(answer: ClientAnswer): String =
            (answer as ClientAnswer.Result).result.content.joinToString("") { (it as ContentBlock.Text).text }
    }
}

/** [phone], but [find] hands out [other] from its [from]-th call on (counting from 1); [asked]: the ids asked for. */
private class Misdirecting(
    private val phone: FakePhone,
    private val other: TaskHandle,
    private val from: Int,
) : PhoneTasks by phone {
    val asked = mutableListOf<TaskId>()

    override fun find(id: TaskId): TaskHandle? {
        asked += id
        return if (asked.size >= from) other else phone.find(id)
    }
}
