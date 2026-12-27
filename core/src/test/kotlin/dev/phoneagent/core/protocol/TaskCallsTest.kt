@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.testing.Golden
import dev.phoneagent.core.testing.InMemoryStoragePort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/** The task-level calls against a phone of fakes. */
class TaskCallsTest {
    private val texts = TaskTexts()
    private val clientTexts = ClientTexts()
    private val storage = InMemoryStoragePort()
    private val audit = McpAudit(storage)
    private val phone = FakePhone()

    private lateinit var client: ClientTasks

    private fun TestScope.calls(config: ClientConfig = ClientConfig()): TaskCalls {
        client = ClientTasks(launchingNothing("no tool task opens here"), backgroundScope, audit, config)
        return TaskCalls(phone, client, backgroundScope)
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

    @Test
    fun `task_run starts a task with what the computer asked, and answers with its report`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            phone.outcome = TaskRunOutcome.Started(task)
            val result = answeredNow(calls(), run("""{"prompt":"打开设置"}""")).result()
            assertEquals(listOf(TaskRunRequest("打开设置", unattended = false, maxSteps = null)), phone.runs)
            assertFalse(result.isError)
            val report = TaskReport.decode(result.text())
            assertEquals(TaskId("t1"), report.taskId)
            assertEquals(TaskReport.State.RUNNING, report.state)
            assertNull(report.timedOut)
            assertNull(storage.files[AUDIT_PATH.value], "nothing audited")
        }

    @Test
    fun `task_run passes unattended and maxSteps on, however the integer is written`() =
        runTest {
            phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Running(1, 1)))
            val calls = calls()
            answeredNow(calls, run("""{"prompt":"a","unattended":true,"maxSteps":7}"""))
            answeredNow(calls, run("""{"prompt":"b","unattended":false,"maxSteps":1e2}"""))
            answeredNow(calls, run("""{"prompt":"c","maxSteps":3.0}"""))
            assertEquals(
                listOf(
                    TaskRunRequest("a", unattended = true, maxSteps = 7),
                    TaskRunRequest("b", unattended = false, maxSteps = 100),
                    TaskRunRequest("c", unattended = false, maxSteps = 3),
                ),
                phone.runs,
            )
        }

    @Test
    fun `a report is the same object as text and as structured content`() =
        runTest {
            phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Done))
            val result = answeredNow(calls(), run("""{"prompt":"a"}""")).result()
            val structured = checkNotNull(result.structuredContent)
            assertEquals(structured, Json.parseToJsonElement(result.text()))
            assertEquals(
                listOf("text"),
                result.content.map {
                    it
                        .toJson()
                        .getValue("type")
                        .jsonPrimitive.content
                },
            )
            assertEquals(JsonObject(emptyMap()), result.meta)
            assertEquals(structured, result.toJson()["structuredContent"])
        }

    @Test
    fun `task_run is refused while the phone's task works, saying nothing of it, audited first`() =
        runTest {
            phone.outcome = TaskRunOutcome.Busy
            val answer = answeredNow(calls(), run("""{"prompt":"a"}""", id = 5))
            assertRefused(texts.busy, answer)
            assertEquals(listOf(line(5, "task_run", "task/busy", null)), auditLines())
        }

    @Test
    fun `task_run is refused while the computer's tool task lives, naming it for task_cancel`() =
        runTest {
            phone.outcome = TaskRunOutcome.ClientBusy(TaskId("pc-1"))
            val answer = answeredNow(calls(), run("""{"prompt":"a"}""", id = 6))
            assertRefused("电脑的工具调用任务还在进行（pc-1），先 task_cancel 它。", answer)
            assertEquals(listOf(line(6, "task_run", "task/clientBusy", "pc-1")), auditLines())
        }

    @Test
    fun `task_run that cannot start says why, each reason its own text and key`() =
        runTest {
            val calls = calls()
            val reasons =
                listOf(
                    TaskRunOutcome.Unavailable.Reason.NO_MODEL to (texts.noModel to "task/noModel"),
                    TaskRunOutcome.Unavailable.Reason.KEY_MISSING to (texts.keyMissing to "task/keyMissing"),
                    TaskRunOutcome.Unavailable.Reason.SIGN_IN_NEEDED to (texts.signInNeeded to "task/signInNeeded"),
                    TaskRunOutcome.Unavailable.Reason.STORAGE to (texts.storage to "task/storage"),
                    TaskRunOutcome.Unavailable.Reason.UNEXPECTED to (texts.unexpected to "task/unexpected"),
                )
            for ((index, entry) in reasons.withIndex()) {
                val (reason, expected) = entry
                phone.outcome = TaskRunOutcome.Unavailable(reason)
                assertRefused(expected.first, answeredNow(calls, run("""{"prompt":"a"}""", id = index.toLong())))
                assertEquals(line(index.toLong(), "task_run", expected.second, null), auditLines().last())
            }
            assertEquals(TaskRunOutcome.Unavailable.Reason.entries, reasons.map { it.first })
            assertEquals(5, reasons.map { it.second.first }.distinct().size)
        }

    @Test
    fun `task_run is refused while the user has paused the computer, and nothing starts`() =
        runTest {
            phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Running(1, 1)))
            val calls = calls()
            client.pause()
            assertRefused(clientTexts.paused, answeredNow(calls, run("""{"prompt":"a"}""", id = 2)))
            assertEquals(emptyList<TaskRunRequest>(), phone.runs)
            assertEquals(listOf(line(2, "task_run", "paused", null)), auditLines())
            client.allow()
            assertFalse(answeredNow(calls, run("""{"prompt":"a"}""")).result().isError)
        }

    @Test
    fun `task_run is refused as paused once a pause is asked for, before it went through`() =
        runTest {
            phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Running(1, 1)))
            val calls = calls()
            val request = client.pauses.ask() // asked for, waiting for the tasks' lock
            assertFalse(client.paused.value)
            assertRefused(clientTexts.paused, answeredNow(calls, run("""{"prompt":"a"}""", id = 2)))
            assertEquals(emptyList<TaskRunRequest>(), phone.runs)
            assertEquals(listOf(line(2, "task_run", "paused", null)), auditLines())
            client.pauses.done(request) // cancelled before it had the lock
            assertFalse(answeredNow(calls, run("""{"prompt":"a"}""")).result().isError)
        }

    @Test
    fun `task_run meeting a pause that waits for the lock behind a tool call is refused as paused, not busy`() =
        runTest {
            val rig = ClientRig(this, listOf(FakeTool("phone_tap")))
            val opening = CompletableDeferred<Unit>()
            rig.onLaunch = { opening.await() }
            val calls = TaskCalls(phone, rig.tasks, backgroundScope)
            // A tool call holds the tasks' lock while its task opens; the user's pause waits for it.
            val holder = async { rig.tasks.submit(ClientRig.call("phone_tap", 1)) }
            runCurrent()
            val pause = async { rig.tasks.pause() }
            runCurrent()
            assertTrue(rig.tasks.pausePending)
            assertFalse(rig.tasks.paused.value)

            val answer = answeredNow(calls, run("""{"prompt":"a"}""", id = 2))
            opening.complete(Unit)
            holder.await()
            pause.await()
            assertRefused(clientTexts.paused, answer)
            assertEquals(emptyList<TaskRunRequest>(), phone.runs, "the phone was not asked")
            assertEquals(
                listOf("paused"),
                rig.storage.text(AUDIT_PATH.value).lines().filter { "task_run" in it }.map {
                    Json
                        .parseToJsonElement(it)
                        .jsonObject
                        .getValue("text")
                        .jsonPrimitive.content
                },
            )
        }

    @Test
    fun `while paused the computer may still follow and cancel its task`() =
        runTest {
            phone.task("t1", Phase.Running(1, 1))
            val calls = calls()
            client.pause()
            assertFalse(answeredNow(calls, status("t1")).result().isError)
            assertFalse(answeredNow(calls, call(TaskTools.CANCEL, """{"taskId":"t1"}""")).result().isError)
            val waited = async { calls.submit(call(TaskTools.WAIT, """{"taskId":"t1"}""")).answer() }
            runCurrent()
            assertFalse(waited.await().result().isError)
        }

    @Test
    fun `arguments that do not fit the schema are refused before anything happens`() =
        runTest {
            phone.task("t1", Phase.Running(1, 1))
            val calls = calls()
            val bad =
                listOf(
                    run("""{}"""),
                    run("""{"prompt":""}"""),
                    run("""{"prompt":"a","maxSteps":1001}"""),
                    run("""{"prompt":"a","reason":"x"}"""),
                    status("""{}"""),
                    call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":60001}"""),
                    call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":999}"""),
                    call(TaskTools.CANCEL, """{"taskId":"${"t".repeat(257)}"}"""),
                )
            for (call in bad) assertRefused(texts.invalidArgs, answeredNow(calls, call))
            assertEquals(emptyList<TaskRunRequest>(), phone.runs)
            assertEquals(0, phone.cancels)
            assertEquals(
                List(bad.size) { "task/invalidArgs" },
                auditLines().map { it.getValue("text").jsonPrimitive.content },
            )
            assertFalse("reason" in storage.text(AUDIT_PATH.value), "no arguments in the audit file")
        }

    @Test
    fun `a refusal whose line cannot be written is an internal error instead`() =
        runTest {
            storage.failing += AUDIT_PATH.value
            phone.outcome = TaskRunOutcome.Busy
            val calls = calls()
            for (call in listOf(run("""{"prompt":"a"}"""), status("nope"), run("""{}"""))) {
                assertEquals(INTERNAL_ERROR, (answeredNow(calls, call) as ClientAnswer.Failed).error.code)
            }
        }

    @Test
    fun `task_status reports the task the phone hands out - its phase, then a log read after it`() =
        runTest {
            val task = phone.task("t1", Phase.Waiting(WaitReason.USER, PromptId("p1")))
            var reads = 0
            task.onLog = {
                reads += 1
                task.records += SessionRecord(reads + 1L, 5L + reads, TurnStarted(1))
                if (reads == 1) task.phaseFlow.value = Phase.Done
            }
            val report = TaskReport.decode(answeredNow(calls(), status("t1")).result().text())
            assertEquals(TaskReport.State.DONE, report.state, "the phase as the first read left it")
            assertEquals(7L, report.updatedAt, "with the log of the read after that phase")
            assertEquals(2, reads)
            assertNull(report.timedOut, "only task_wait sets it")
            assertEquals(listOf(TaskId("t1"), TaskId("t1")), phone.found, "asked for again before the report")
        }

    @Test
    fun `an id the phone does not hand out is no task, and the id is not audited`() =
        runTest {
            phone.task("t1", Phase.Done)
            val calls = calls()
            val ids = listOf("t2", "   ", "t\u0001", "x".repeat(200) + "😀".repeat(56))
            for ((index, id) in ids.withIndex()) {
                val payload = buildJsonObject { put("taskId", id) }.toString()
                for (tool in listOf(TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL)) {
                    assertRefused(texts.noTask, answeredNow(calls, call(tool, payload, index.toLong())), "$tool $id")
                }
            }
            assertEquals(List(3) { TaskId("t2") }, phone.found, "a string that is no task id is not even looked up")
            assertEquals(0, phone.cancels)
            assertEquals(setOf("task/noTask"), auditLines().map { it.getValue("text").jsonPrimitive.content }.toSet())
            assertTrue(auditLines().all { it["taskId"] == JsonNull })
        }

    @Test
    fun `a task the computer started is no task once the phone no longer hands it out`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            phone.outcome = TaskRunOutcome.Started(task)
            val calls = calls()
            assertFalse(answeredNow(calls, run("""{"prompt":"a"}""")).result().isError)
            phone.forget("t1")
            for (tool in listOf(TaskTools.STATUS, TaskTools.WAIT, TaskTools.CANCEL)) {
                assertRefused(texts.noTask, answeredNow(calls, call(tool, """{"taskId":"t1"}""")), tool)
            }
            assertEquals(0, task.cancels)
        }

    @Test
    fun `a log that cannot be read is an internal error, with nothing of the failure`() =
        runTest {
            val task = phone.task("t1", Phase.Done)
            task.onLog = { throw IOException("/data/secret/path") }
            val answer = answeredNow(calls(), status("t1")) as ClientAnswer.Failed
            assertEquals(JsonRpcError(INTERNAL_ERROR, "Internal error"), answer.error)
        }

    @Test
    fun `task_wait waits until the task stops running, then reports it not timed out`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            val answer = async { calls().submit(call(TaskTools.WAIT, """{"taskId":"t1"}""")).answer() }
            advanceTimeBy(10_000)
            runCurrent()
            assertFalse(answer.isCompleted)
            task.phaseFlow.value = Phase.Running(1, 2)
            runCurrent()
            assertFalse(answer.isCompleted, "another step is still running")
            task.phaseFlow.value = Phase.Waiting(WaitReason.HANDOFF, PromptId("p1"))
            runCurrent()
            assertTrue(answer.isCompleted)
            val report = TaskReport.decode(answer.await().result().text())
            assertEquals(false, report.timedOut)
            assertEquals(TaskReport.State.WAITING_FOR_USER, report.state)
            assertEquals(10_000, currentTime)
        }

    @Test
    fun `task_wait returns at once for a task that does not run`() =
        runTest {
            val calls = calls()
            for (phase in listOf(
                Phase.Done,
                Phase.Idle,
                Phase.Stopped(StopCause.USER),
                Phase.Waiting(WaitReason.LOCK, null),
            )) {
                phone.task("t1", phase)
                val report =
                    TaskReport.decode(
                        answeredNow(calls, call(TaskTools.WAIT, """{"taskId":"t1"}""")).result().text(),
                    )
                assertEquals(false, report.timedOut, "$phase")
            }
        }

    @Test
    fun `task_wait times out after 30 seconds by default, reporting the task still running`() =
        runTest {
            phone.task("t1", Phase.Running(1, 1))
            val answer = async { calls().submit(call(TaskTools.WAIT, """{"taskId":"t1"}""")).answer() }
            advanceTimeBy(29_999)
            runCurrent()
            assertFalse(answer.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(answer.isCompleted)
            val report = TaskReport.decode(answer.await().result().text())
            assertEquals(true, report.timedOut)
            assertEquals(TaskReport.State.RUNNING, report.state)
        }

    @Test
    fun `task_wait times out at the timeout asked for, up to the configured longest wait`() =
        runTest {
            phone.task("t1", Phase.Running(1, 1))
            for ((config, timeout) in listOf(ClientConfig() to 1_000L, ClientConfig(maxWaitMs = 120_000) to 120_000L)) {
                val start = currentTime
                val answer =
                    async {
                        calls(
                            config,
                        ).submit(call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":$timeout}""")).answer()
                    }
                advanceTimeBy(timeout - 1)
                runCurrent()
                assertFalse(answer.isCompleted, "$timeout")
                advanceTimeBy(1)
                runCurrent()
                assertEquals(true, TaskReport.decode(answer.await().result().text()).timedOut)
                assertEquals(start + timeout, currentTime)
            }
            val short = ClientConfig(maxWaitMs = 5_000)
            val answer = async { calls(short).submit(call(TaskTools.WAIT, """{"taskId":"t1"}""")).answer() }
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(answer.isCompleted, "the default is the longest wait when that is shorter")
        }

    @Test
    fun `task_cancel stops the task, then reports it stopped`() =
        runTest {
            val task = phone.task("t1", Phase.Running(1, 1))
            val report =
                TaskReport.decode(
                    answeredNow(calls(), call(TaskTools.CANCEL, """{"taskId":"t1"}""")).result().text(),
                )
            assertEquals(1, phone.cancels)
            assertEquals(TaskReport.State.STOPPED, report.state)
            assertEquals(TaskReport.Stop.USER, report.stopCause)
            assertNull(report.timedOut, "only task_wait sets it")
            assertEquals(Phase.Stopped(StopCause.USER), task.phaseFlow.value)
        }

    @Test
    fun `a call given up gets no answer, but the work it started goes on`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val go = CompletableDeferred<Unit>()
            phone.outcome = TaskRunOutcome.Started(phone.task("t1", Phase.Running(1, 1)))
            phone.gate = {
                started.complete(Unit)
                go.await()
            }
            val call = calls().submit(run("""{"prompt":"a"}"""))
            val answer = async { call.answer() }
            started.await()
            call.cancel()
            runCurrent()
            assertEquals(ClientAnswer.GivenUp, answer.await())
            go.complete(Unit)
            runCurrent()
            assertEquals(1, phone.runs.size, "the task started all the same")
            assertEquals(ClientAnswer.GivenUp, call.answer(), "given up, it stays so")
            assertNull(call.waitingFor)
        }

    @Test
    fun `an answer is given once, and a waiter cancelled before it can ask again`() =
        runTest {
            phone.task("t1", Phase.Running(1, 1))
            val call = calls().submit(call(TaskTools.WAIT, """{"taskId":"t1","timeoutMs":1000}"""))
            val first = async { call.answer() }
            runCurrent()
            first.cancel()
            advanceTimeBy(1_000)
            runCurrent()
            assertFalse(call.answer().result().isError, "the cancelled wait took nothing")
            assertEquals(INTERNAL_ERROR, (call.answer() as ClientAnswer.Failed).error.code)
            call.cancel()
            assertEquals(ClientAnswer.GivenUp, call.answer(), "a cancel after the answer is harmless")
        }

    @Test
    fun `refusal keys are distinct from the client refusals' and name a TaskTexts field`() {
        val keys = TaskRefusal.entries.map { it.key } + RefusalText.entries.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        val fields =
            TaskTexts::class.java.declaredFields
                .map { it.name }
                .toSet()
        for (refusal in TaskRefusal.entries) assertTrue(refusal.key.removePrefix("task/") in fields, refusal.key)
    }

    @Test
    fun `golden - the task texts`() {
        val lines =
            listOf(
                "busy: ${texts.busy}",
                "clientBusyFor(pc-1): ${texts.clientBusyFor(TaskId("pc-1"))}",
                "noTask: ${texts.noTask}",
                "invalidArgs: ${texts.invalidArgs}",
                "noModel: ${texts.noModel}",
                "keyMissing: ${texts.keyMissing}",
                "signInNeeded: ${texts.signInNeeded}",
                "storage: ${texts.storage}",
                "unexpected: ${texts.unexpected}",
            )
        Golden.assertMatches("mcp/task-texts.expected.txt", lines.joinToString("\n"))
    }

    private fun assertRefused(
        text: String,
        answer: ClientAnswer,
        label: String = text,
    ) {
        val result = answer.result()
        assertTrue(result.isError, label)
        assertEquals(text, result.text(), label)
        assertNull(result.structuredContent, label)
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

        fun run(
            arguments: String,
            id: Long = 1,
        ) = call(TaskTools.RUN, arguments, id)

        /** `task_status` of task [taskId], or with [taskId] as the whole arguments when it is an object. */
        fun status(taskId: String): McpOutcome.Call =
            call(TaskTools.STATUS, if (taskId.startsWith("{")) taskId else """{"taskId":"$taskId"}""")

        fun ClientAnswer.result(): CallToolResult = (this as ClientAnswer.Result).result

        fun CallToolResult.text(): String = content.joinToString("") { (it as ContentBlock.Text).text }
    }
}
