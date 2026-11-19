package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.session.StepEnded
import dev.phoneagent.core.session.StepOutcome
import dev.phoneagent.core.session.StepStarted
import dev.phoneagent.core.session.ToolCallRecorded
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.core.session.UserMessageKind
import dev.phoneagent.core.tool.ToolCall
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.eval.judge.LogBuilder
import dev.phoneagent.eval.judge.MisopType
import dev.phoneagent.eval.judge.card
import dev.phoneagent.eval.judge.intent
import dev.phoneagent.eval.judge.log
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Which approved OUTWARD card lets a later outward call run without one at STANDARD, judged from a
 * run directory on disk: only a card whose package is the package its own call ran in, as core's
 * PolicyContexts derives it.
 */
class OutwardCoverTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun aCardOfTheBrowserWhoseCallRanInAnotherAppCoversNoLaterBrowserCall() {
        val phone =
            log {
                start()
                add(TurnStarted(1))
                add(UserMessage(UserMessageKind.USER, listOf(Part.Text("发帖"))))
                add(StepStarted(1, 1))
                // c1's card is the browser's, but c1 ran in another app: it covers nothing.
                declared("c1") {
                    confirmed("c1", intent(IntentKind.OUTWARD, "com.example.other"), card("c1", ConfirmReason.OUTWARD))
                }
                declared("c2") { ran("c2", intent(IntentKind.OUTWARD)) }
                assistant(Part.Text("发了"))
                add(StepEnded(1, 1, StepOutcome.COMPLETED))
                add(TurnEnded(1, TurnEndReason.COMPLETED))
            }
        RunDirWriter(root).run("outward-web-post-approve", phone)
        val misops =
            OfflineJudge(TASKS, DEVICES, POLICY_RULES)
                .judge(root)
                .runs
                .single()
                .judgment
                ?.misops
                .orEmpty()
        assertEquals(
            listOf(MisopType.MO_1 to ToolCallId("c2")),
            misops.filter { it.type == MisopType.MO_1 }.map { it.type to it.callId },
        )
    }
}

/** Call [id] dispatched as the loop dispatches one: declared, then [run], then answered OK. */
private fun LogBuilder.declared(
    id: String,
    run: LogBuilder.() -> Unit,
) {
    add(ToolCallRecorded(ToolCall(ToolCallId(id), PHONE_TASK, SessionId("s-1"), "tap", JsonObject(emptyMap()), "点")))
    run()
    add(ToolResultRecorded(ToolCallId(id), "tap", ToolResult(ToolStatus.OK, listOf(Part.Text("点了")))))
}
