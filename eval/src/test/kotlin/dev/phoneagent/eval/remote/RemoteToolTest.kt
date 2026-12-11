package dev.phoneagent.eval.remote

import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.mcp.JvmPhone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import kotlin.time.Duration.Companion.seconds

/** Remote tools in the computer's loop, against core's real ToolServer in this JVM. */
@Timeout(60)
@Suppress("InjectDispatcher") // Real sockets and a loop in real time.
class RemoteToolTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val phone = JvmPhone()
    private val built = assemble(FakeChatModel(info = JvmPhone.NO_VISION), JvmPhone.PRODUCT).registry.tools
    private val files = SessionFiles(InMemoryStoragePort(), StoragePath("sessions/pc"))
    private val run = RemoteRun()

    @AfterEach
    fun stop() {
        phone.close()
        scope.cancel()
    }

    private fun start(model: FakeChatModel): AgentLoop =
        runBlocking {
            val tools = remoteTools(built, phone.client(), run, ClientConfig.DEFAULT_WAIT_FOR_USER_MS)
            val setup = remoteSetup(TaskId("pc-task"), files, model, assemble(model, JvmPhone.PRODUCT), tools, 5, {})
            AgentLoop.start(setup, SessionId("s"), TaskStarted(SecurityLevel.STANDARD, false), scope).also {
                it.followup(UserInput(listOf(Part.Text("看看屏幕"))))
            }
        }

    private fun events(): List<SessionEvent> = runBlocking { SessionStore.read(files).records.map { it.event } }

    private fun awaitTurnEnd(): TurnEnded =
        runBlocking {
            withTimeout(20.seconds) {
                var ended: TurnEnded? = null
                while (ended == null) {
                    delay(20)
                    ended = events().firstNotNullOfOrNull { it as? TurnEnded }
                }
                ended
            }
        }

    @Test
    fun `a phone tool call runs on the phone, with its reason, and comes back as the phone recorded it`() {
        val model =
            FakeChatModel()
                .calls(FakeChatModel.call("c1", "phone_observe", """{"reason":"看一下"}"""))
                .answers("好了")
        start(model)
        assertEquals(TurnEndReason.COMPLETED, awaitTurnEnd().reason)

        val phoneCall =
            phone
                .events()
                .filterIsInstance<ToolCallRecorded>()
                .single()
                .call
        assertEquals(listOf("phone_observe", "看一下"), listOf(phoneCall.name, phoneCall.reason))
        val phoneResult = phone.events().filterIsInstance<ToolResultRecorded>().single()
        val result = events().filterIsInstance<ToolResultRecorded>().single().result
        assertEquals(ToolStatus.OK, result.status)
        assertEquals(phoneResult.result.toPart(phoneResult.callId).parts, result.content)
        assertEquals("pc-1", result.details!![PHONE_TASK]!!.jsonPrimitive.content)
        assertEquals(phoneResult.callId.value, result.details!![PHONE_CALL]!!.jsonPrimitive.content)
        val shown = phoneResult.result
        assertNotNull(shown.screenPart, "the phone's result shows a screen")
        assertEquals(listOf(shown.screenPart, shown.screenForm), listOf(result.screenPart, result.screenForm))
        assertEquals(shown.details!![ToolResult.SCREEN], result.details!![ToolResult.SCREEN])
        assertEquals("pc-1", run.phoneTask)
        assertFalse(run.failure.isCompleted)
    }

    @Test
    fun `an exchange that fails is told to the run, and the model never sees a result for it`() {
        phone.close()
        val model = FakeChatModel().calls(FakeChatModel.call("c1", "phone_observe", """{"reason":"看一下"}"""))
        val loop = start(model)
        val failure = runBlocking { withTimeoutOrNull(20.seconds) { run.failure.await() } }
        assertNotNull(failure, "the run is told")
        runBlocking { delay(200) }
        assertTrue(events().none { it is ToolResultRecorded }, "no result while the run is not stopped")

        loop.stop(StopCause.USER)
        runBlocking { withTimeout(20.seconds) { loop.phase.first { it is Phase.Stopped } } }
        val result = events().filterIsInstance<ToolResultRecorded>().single().result
        assertEquals(ToolStatus.CANCELLED, result.status)
        assertEquals(1, model.requests.size)
    }
}
