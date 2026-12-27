package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.AgentLoop
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserInput
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.assembly.ProductConfig
import dev.phoneagent.core.assembly.assemble
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.SessionFiles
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A send on a chat whose window the port read in part (a subtree deeper than it reads), through
 * the real port, the product's rules and the agent loop, at the autonomous level: the rules ask
 * the user for it at every level, as what is sent and to whom cannot be read. The user is asked
 * only for a press the port makes on such a window: by ref on an element off the cut path. A tap
 * at a point there, or by ref on the cut path, is not made, so no card is shown; the model gets
 * the stale result the port gives, and nothing is pressed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class PartialWindowSendTest {
    /** One shape: where the subtree too deep to read is, and how the send is pressed. */
    private data class Cell(
        val inRow: Boolean,
        val byRef: Boolean,
    ) {
        override fun toString(): String =
            "${if (inRow) "in a row" else "outside lists"}, ${if (byRef) "by ref" else "at a point"}"
    }

    /** What one run ended with. */
    private data class Ended(
        val asked: Int,
        val started: Boolean,
        val status: ToolStatus,
        val staleReason: String?,
        val clicks: Int,
        val strokes: Int,
    )

    @Test
    fun theUserIsAskedOnlyForAPressThePortMakes() =
        runTest(timeout = 120.seconds) {
            val ended = CELLS.associateWith { run(it) }
            val expected =
                mapOf(
                    Cell(inRow = false, byRef = true) to Ended(0, false, ToolStatus.ERROR, "UNRELIABLE", 0, 0),
                    Cell(inRow = false, byRef = false) to Ended(0, false, ToolStatus.ERROR, "MOVED", 0, 0),
                    Cell(inRow = true, byRef = true) to Ended(1, true, ToolStatus.OK, null, 1, 0),
                    Cell(inRow = true, byRef = false) to Ended(0, false, ToolStatus.ERROR, "COVERED", 0, 0),
                )
            assertEquals(expected, ended)
        }

    /**
     * Runs one task whose model observes, then presses the send button as [cell] says, then
     * answers; every card shown is approved.
     */
    private suspend fun TestScope.run(cell: Cell): Ended {
        val press = planned(cell)
        val host = FakeHost()
        val send = host.partlyReadChat(cell.inRow)
        val model =
            FakeChatModel()
                .calls(call("look", "phone_observe"))
                .calls(call(SEND.value, "phone_tap", press))
                .answers("Done")
        val product = assemble(model, ProductConfig(setOf(OWN), setOf("PhoneAgent")))
        val files = SessionFiles(InMemoryStoragePort(), StoragePath("sessions/partial-send"))
        val setup =
            product.setup(
                TaskId("task"),
                files,
                mainPort(host, analyzer = product.analyzer),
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
                TaskStarted(SecurityLevel.AUTONOMOUS, unattended = false),
                CoroutineScope(coroutineContext + loopJob),
            )
        try {
            loop.followup(UserInput(listOf(Part.Text("给张三发明天见"))))
            withTimeout(25_000) {
                while (true) {
                    val phase = loop.phase.first { it == Phase.Done || (it is Phase.Waiting && it.promptId != null) }
                    if (phase == Phase.Done) break
                    loop.answer((phase as Phase.Waiting).promptId!!, UserReply.Approve)
                    loop.phase.first { it != phase }
                }
            }
            loop.stop(StopCause.USER)
            withTimeout(2_000) { loop.phase.first { it is Phase.Stopped } }
        } finally {
            withTimeout(2_000) { loopJob.cancelAndJoin() }
        }
        val events = SessionStore.read(files).records.map { it.event }
        val result = events.filterIsInstance<ToolResultRecorded>().single { it.callId == SEND }.result
        return Ended(
            asked = events.filterIsInstance<ApprovalAsked>().size,
            started = events.filterIsInstance<ToolStarted>().any { it.callId == SEND },
            status = result.status,
            staleReason = (result.details?.get("staleReason") as? JsonPrimitive)?.content,
            clicks = send.log.ids.count { it == AccessibilityNodeInfo.ACTION_CLICK },
            strokes = host.gestures.size,
        )
    }

    /**
     * The `phone_tap` arguments that press the send button of [cell]'s chat as the model sees it:
     * read by a port of its own on the same display, whose first snapshot is `s1` as the task's is.
     */
    private suspend fun TestScope.planned(cell: Cell): String {
        val host = FakeHost()
        host.partlyReadChat(cell.inRow)
        val seen = mainPort(host).snapshot()
        val send = seen.elements.first { it.name == "发送" }
        val center = send.bounds.center()
        val target = if (cell.byRef) """"ref":"${send.ref.value}"""" else """"x":${center.x},"y":${center.y}"""
        return """{"screen":"${seen.id.value}",$target,"reason":"发消息"}"""
    }

    private companion object {
        val SEND = ToolCallId("send")
        val CELLS =
            listOf(
                Cell(inRow = false, byRef = true),
                Cell(inRow = false, byRef = false),
                Cell(inRow = true, byRef = true),
                Cell(inRow = true, byRef = false),
            )
    }
}

/**
 * A chat with 张三 whose draft 明天见 is ready to send, and a subtree deeper than the port reads
 * ([ScreenReader.MAX_DEPTH]): in a row of the message list when [inRow], else under the
 * window's root beside the send button. Returns the send button.
 */
internal fun FakeHost.partlyReadChat(inRow: Boolean): AccessibilityNodeInfo {
    var deep = node("android.widget.TextView", Rect(0, 1750, 400, 1800)) { text = "很深的说明" }
    repeat(
        ScreenReader.MAX_DEPTH,
    ) { deep = node("android.widget.FrameLayout", Rect(0, 1700, 1000, 1840)).with(deep) }
    if (inRow) {
        deep =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 150, 1000, 1840)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            }.with(
                node("android.widget.FrameLayout", Rect(0, 150, 1000, 400))
                    .with(node("android.widget.TextView", Rect(50, 160, 950, 390)) { text = "在吗" }),
                node("android.widget.FrameLayout", Rect(0, 1700, 1000, 1840)).with(deep),
            )
    }
    val send = button("发送", Rect(850, 1850, 990, 1950), viewId = "send")
    show(
        node("android.widget.TextView", Rect(100, 40, 600, 100)) { text = "张三" },
        node("android.widget.EditText", Rect(50, 1850, 800, 1950)) {
            text = "明天见"
            isEditable = true
            isFocused = true
        },
        send,
        deep,
    )
    return send
}
