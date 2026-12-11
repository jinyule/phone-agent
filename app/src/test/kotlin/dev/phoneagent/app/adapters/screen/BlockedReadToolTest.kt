package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.ChatResponse
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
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
import dev.phoneagent.core.tools.ToolsConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

private const val PKG = "com.example.settings"

/** How long the blocked window query takes: well past the tools' budgets. */
private const val BLOCKED_MS = 30_000L

/** The longest the task is given, in virtual time: past [BLOCKED_MS], so a late result is still seen. */
private const val TASK_MS = 60_000L

/**
 * Tools whose read of the display blocks in a window query, through the agent loop: the call's
 * timeout ends it when the tool's budget runs out, not once the blocked query returns, and the
 * log records it then.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class BlockedReadToolTest {
    private val host = FakeHost()
    private val close = button("Close", Rect(0, 200, 1000, 300), PKG)
    private val returned = CompletableDeferred<Unit>()

    init {
        host.show(close, pkg = PKG)
    }

    /** The next window query blocks for [BLOCKED_MS], the virtual clock moving on while it blocks. */
    private fun TestScope.blockNextWindowQuery() {
        host.onWindows = {
            host.onWindows = {}
            try {
                testScheduler.advanceTimeBy(BLOCKED_MS)
            } finally {
                returned.complete(Unit)
            }
        }
    }

    /** Looks at the screen, taps Close by the ref it read there ([beforeTap] runs as it asks), then answers. */
    private fun tapModel(beforeTap: () -> Unit): FakeChatModel =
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
                beforeTap()
                val tap = """{"screen":"s1","ref":"$ref","reason":"close the dialog"}"""
                ChatResponse(listOf(call(TAP.value, "phone_tap", tap)), StopReason.TOOL_USE)
            }.answers("Done")

    /** Runs "Close the dialog." with [model] on the port of the product's assembly until done; the log. */
    private suspend fun TestScope.runTask(model: FakeChatModel): List<SessionRecord> {
        val product = assemble(model, ProductConfig(setOf(OWN), setOf("PhoneAgent")))
        val port = mainPort(host, analyzer = product.analyzer)
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("sessions/blocked-read"))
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
            withTimeout(TASK_MS) { loop.phase.first { it == Phase.Done } }
            loop.stop(StopCause.USER)
            withTimeout(2_000) { loop.phase.first { it is Phase.Stopped } }
        } finally {
            withTimeout(2_000) { loopJob.cancelAndJoin() }
        }
        withTimeout(BLOCKED_MS) { returned.await() }
        return SessionStore.read(files).records
    }

    /** The result of call [id] in [records], and how long after its start it was recorded. */
    private fun resultOf(
        records: List<SessionRecord>,
        id: ToolCallId,
    ): Pair<ToolStatus, Long> {
        val result = records.single { (it.event as? ToolResultRecorded)?.callId == id }
        val started = records.single { (it.event as? ToolStarted)?.callId == id }
        return (result.event as ToolResultRecorded).result.status to result.time - started.time
    }

    @Test
    fun aTapBlockedInItsReadBeforeTheTapTimesOutAtItsBudget() =
        runTest(timeout = 10.seconds) {
            val model = tapModel { blockNextWindowQuery() }

            val records = runTask(model)

            model.assertConsumed()
            assertEquals(ToolStatus.TIMEOUT to ToolsConfig().actionTimeoutMs, resultOf(records, TAP))
            assertFalse("nothing clicked", close.clicked)
        }

    @Test
    fun aTapBlockedInItsReadBackTimesOutAtItsBudget() =
        runTest(timeout = 10.seconds) {
            close.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_CLICK) blockNextWindowQuery()
                true
            }
            val model = tapModel {}

            val records = runTask(model)

            model.assertConsumed()
            assertEquals(ToolStatus.TIMEOUT to ToolsConfig().actionTimeoutMs, resultOf(records, TAP))
            assertEquals(1, close.log.ids.count { it == AccessibilityNodeInfo.ACTION_CLICK })
        }

    @Test
    fun anObserveBlockedInItsReadTimesOutAtItsBudget() =
        runTest(timeout = 10.seconds) {
            val model =
                FakeChatModel()
                    .calls(call(OBSERVE.value, "phone_observe", """{"image":false,"reason":"look at the dialog"}"""))
                    .answers("Done")
            blockNextWindowQuery()

            val records = runTask(model)

            model.assertConsumed()
            assertEquals(ToolStatus.TIMEOUT to ToolsConfig().observeTimeoutMs, resultOf(records, OBSERVE))
        }
}

private val TAP = ToolCallId("tap-call")
private val OBSERVE = ToolCallId("observe-call")
