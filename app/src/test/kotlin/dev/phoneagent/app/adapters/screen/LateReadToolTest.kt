package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TaskStarted
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.ToolStarted
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.InMemoryStoragePort
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

private const val PKG = "com.example.settings"

/**
 * A tap the policy lets through, on a secure screen whose read backs are slow (each capture of
 * the window runs out its wait), through the agent loop: the tool reports the tap and its first
 * read back within the tool's budget, the same to the log and to the next model request.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LateReadToolTest {
    private val tapCall = ToolCallId("tap-call")
    private val host = FakeHost()
    private val close = button("Close", Rect(0, 200, 1000, 300), PKG)
    private lateinit var script: Job

    init {
        host.show(close, pkg = PKG)
    }

    /** Looks at the screen, taps Close by the ref it read there, then answers. */
    private fun model(): FakeChatModel =
        FakeChatModel()
            .calls(call("observe-call", "phone_observe", """{"image":false,"reason":"look at the dialog"}"""))
            .then { request, _ ->
                val page =
                    request.messages
                        .flatMap { it.parts }
                        .filterIsInstance<Part.ToolResult>()
                        .single { it.id.value == "observe-call" }
                        .parts
                        .filterIsInstance<Part.Text>()
                        .joinToString("\n") { it.text }
                val ref = requireNotNull(Regex("@(e[0-9]+).*Close").find(page)) { page }.groupValues[1]
                val tap = """{"screen":"s1","ref":"$ref","reason":"close the dialog"}"""
                ChatResponse(listOf(call(tapCall.value, "phone_tap", tap)), StopReason.TOOL_USE)
            }.answers("Done")

    /**
     * The window is marked secure; once Close is clicked, the click sends its own event at once and
     * a windows change 500 ms later, and each capture of the window runs out its wait.
     */
    private suspend fun TestScope.slowOnceClicked(port: AndroidScreen) {
        host.takeWindowShot = { Screenshot.Secure }
        assertNull(port.frame())
        close.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                host.takeWindowShot = {
                    delay(ScreenTimings().screenshotWaitMs + 1)
                    Screenshot.Secure
                }
                script =
                    launch {
                        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_VIEW_CLICKED, PKG, null, 1))
                        delay(500)
                        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 1))
                    }
            }
            true
        }
    }

    /** Runs "Close the dialog." with [model] on the port of the product's assembly until done; the log. */
    private suspend fun TestScope.runTask(model: FakeChatModel): List<SessionRecord> {
        val product = assemble(model, ProductConfig(setOf(OWN), setOf("PhoneAgent")))
        val port = mainPort(host, analyzer = product.analyzer)
        slowOnceClicked(port)
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("sessions/late-read"))
        val setup =
            product.setup(
                TaskId("task"),
                files,
                port,
                surfaces = null,
                apps = null,
                clock = Clock { currentTime },
                timeSource = testScheduler.timeSource,
            )
        val loopJob = Job(coroutineContext[Job])
        val loop =
            AgentLoop.start(
                setup,
                SessionId("session"),
                TaskStarted(SecurityLevel.STANDARD, unattended = false),
                CoroutineScope(coroutineContext + loopJob),
            )
        try {
            loop.followup(UserInput(listOf(Part.Text("Close the dialog."))))
            withTimeout(25_000) { loop.phase.first { it == Phase.Done } }
            loop.stop(StopCause.USER)
            withTimeout(2_000) { loop.phase.first { it is Phase.Stopped } }
        } finally {
            withTimeout(2_000) { loopJob.cancelAndJoin() }
        }
        withTimeout(1_000) { script.join() }
        return SessionStore.read(files).records
    }

    @Test
    fun aTapOnASlowSecureScreenIsReportedNotTimedOut() =
        runTest(timeout = 10.seconds) {
            val model = model()

            val records = runTask(model)

            val events = records.map { it.event }
            val result = events.filterIsInstance<ToolResultRecorded>().single { it.callId == tapCall }
            val acted = events.filterIsInstance<ScreenActed>().single { it.callId == tapCall }
            val startedAt = records.single { (it.event as? ToolStarted)?.callId == tapCall }.time
            val resultAt = records.single { it.event == result }.time
            val delivered =
                model.requests
                    .last()
                    .messages
                    .flatMap { it.parts }
                    .filterIsInstance<Part.ToolResult>()
                    .single { it.id == tapCall }
            model.assertConsumed()
            assertEquals(ToolStatus.OK, result.result.status)
            assertEquals(ActionOutcome.Status.Ok, acted.outcome.status)
            assertEquals(ActionOutcome.Effect.NO_CHANGE, acted.outcome.effect)
            assertEquals("the first read back", SnapshotId("s2"), acted.outcome.after?.id)
            assertFalse(delivered.isError)
            assertEquals(result.result.content, delivered.parts)
            val text = delivered.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
            assertTrue(text, "画面没有变化" in text)
            assertEquals("settle, then one read back", 10_300L, resultAt - startedAt)
            assertEquals(1, close.log.ids.count { it == AccessibilityNodeInfo.ACTION_CLICK })
        }
}
