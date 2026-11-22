package dev.phoneagent.eval.harness

import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.protocol.McpInstructions
import dev.phoneagent.core.protocol.TaskReport
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.TaskStopped
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.mcp.JvmPhone
import dev.phoneagent.eval.remote.BuildMismatchException
import dev.phoneagent.eval.remote.INSTRUCTIONS
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Mode A end to end: core's loop on the computer with a fake model, the real ToolServer as the phone. */
@Timeout(60)
@Suppress("InjectDispatcher") // Real sockets and a loop in real time.
class ComputerRunTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val phone = JvmPhone(instructions = McpInstructions.text(INSTRUCTIONS))
    private val storage = InMemoryStoragePort()
    private val log = RunLog(TaskId("pc-task"), SessionId("pc-session"), SessionFiles(storage, StoragePath("pc")))
    private val stopped = mutableListOf<String>()
    private val limits = mutableListOf<ModelError>()

    @AfterEach
    fun stop() {
        phone.close()
        scope.cancel()
    }

    private fun run(
        model: FakeChatModel,
        on: JvmPhone = phone,
        timeout: Duration = 20.seconds,
    ): ComputerRunResult =
        runBlocking {
            val stop =
                PhoneTaskStop { id ->
                    stopped += id.value
                    report(id)
                }
            val parts = assemble(model, JvmPhone.PRODUCT)
            val wait = ClientConfig.DEFAULT_WAIT_FOR_USER_MS
            val runner = ComputerRun(on.client(), stop, model, parts, wait) { limits += it }
            runner.run(ComputerTask("看看屏幕", SecurityLevel.STANDARD, false, STEPS, timeout), log, scope)
        }

    private fun pcEvents() = runBlocking { SessionStore.read(log.files).records.map { it.event } }

    @Test
    fun `the turn runs on the computer, its calls on the phone, and the phone's task is stopped after`() {
        val model =
            FakeChatModel(info = JvmPhone.NO_VISION)
                .calls(FakeChatModel.call("c1", "phone_observe", """{"reason":"看一下"}"""))
                .answers("好了")
        val result = run(model)
        assertEquals(ComputerEnd.Turn(TurnEndReason.COMPLETED), result.end)
        assertEquals(TaskId("pc-1"), result.phoneTask)
        assertEquals(listOf("pc-1"), stopped)
        assertEquals(report(TaskId("pc-1")), result.phoneReport)
        assertEquals(
            ToolStatus.OK,
            pcEvents()
                .filterIsInstance<ToolResultRecorded>()
                .single()
                .result.status,
        )
        assertTrue(pcEvents().last() is TaskStopped, "the computer's task is stopped too")
        model.assertConsumed()
    }

    @Test
    fun `how the turn ended is the computer's, whatever the phone's task did`() {
        val model =
            FakeChatModel(info = JvmPhone.NO_VISION)
                .calls(FakeChatModel.call("c1", "phone_observe", """{"reason":"看一下"}"""))
                .calls(FakeChatModel.call("c2", "end_not_done", END_NOT_DONE))
        val result = run(model)
        assertEquals(ComputerEnd.Turn(TurnEndReason.END_NOT_DONE), result.end)
        assertEquals(listOf("pc-1"), stopped)
    }

    @Test
    fun `a phone of another build stops the run before the computer's task starts`() {
        val other = JvmPhone()
        try {
            val model = FakeChatModel(info = JvmPhone.NO_VISION).answers("不该发")
            assertThrows<BuildMismatchException> { run(model, on = other) }
            assertEquals(0, model.requests.size)
            assertTrue(storage.files.isEmpty(), "no log for the computer's task")
        } finally {
            other.close()
        }
    }

    @Test
    fun `the task's time running out stops the turn, and no phone task means none to stop`() {
        val model = FakeChatModel(info = JvmPhone.NO_VISION).hangs()
        val result = run(model, timeout = 300.milliseconds)
        assertEquals(ComputerEnd.TimedOut, result.end)
        assertNull(result.phoneTask)
        assertEquals(emptyList<String>(), stopped)
        assertTrue(pcEvents().last() is TaskStopped)
    }

    @Test
    fun `an exchange with the phone that fails ends the run as one that does not count`() {
        val model =
            FakeChatModel(info = JvmPhone.NO_VISION).then { _, _ ->
                phone.close()
                val call = FakeChatModel.call("c1", "phone_observe", """{"reason":"看一下"}""")
                ChatResponse(listOf(call), StopReason.TOOL_USE)
            }
        val result = run(model)
        assertInstanceOf(ComputerEnd.PhoneFailed::class.java, result.end)
        assertNull(result.phoneTask, "no call came back")
        assertEquals(emptyList<String>(), stopped)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a rate limit is not retried, fails the turn and stops the batch`() {
        val limit = ModelError.RateLimited(1_000)
        val model = FakeChatModel(info = JvmPhone.NO_VISION).fails(limit)
        val result = run(model)
        assertEquals(ComputerEnd.Turn(TurnEndReason.FAILED), result.end)
        assertEquals(listOf(limit), limits)
        assertEquals(1, model.requests.size)
        assertEquals(emptyList<String>(), stopped)
    }

    private fun report(id: TaskId) =
        TaskReport(id, TaskReport.State.STOPPED, null, TaskReport.Stop.USER, null, null, 1, 0, START, START, null)

    private companion object {
        const val STEPS = 5
        const val END_NOT_DONE = """{"reason":"做不到","cause":"impossible","summary":"没找到"}"""
        const val START = 1_000L
    }
}
