@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.deriveMessages
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A cold launch that did not restart the app's process ([OutcomeNote.NOT_RESTARTED], WP14 D PR1
 * r1 S4) is told to the model from the log: the note is written with `screen/launch` and read
 * back, and the request rebuilt from the log has the sentence that says so.
 */
class AgentLoopLaunchNoteTest {
    @Test
    fun `a launch that did not restart its app is logged with the note, and the request from the log says so`() =
        runTest {
            val after = Screens.CHAT.copy(id = SnapshotId("s2"))
            val launched =
                ActionOutcome(
                    ActionOutcome.Status.Ok,
                    ActionOutcome.Effect.NEW_APP,
                    after = after,
                    notes = setOf(OutcomeNote.NOT_RESTARTED),
                )
            val model =
                FakeChatModel()
                    .calls(call("c1", "phone_launch", """{"app":"com.tencent.mm","cold":true,"reason":"从首页重新打开"}"""))
                    .answers("好了")
            val harness =
                LoopHarness(
                    this,
                    model,
                    tools = PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON)),
                    screen = ScriptedScreen(Screens.CHAT).answers(launched),
                )

            harness.start().followup(text("重新打开微信"))
            advanceUntilIdle()

            val records = harness.records()
            assertEquals(
                listOf(setOf(OutcomeNote.NOT_RESTARTED)),
                records.map { it.event }.only<ScreenLaunched>().map { it.outcome.notes },
            )
            val told =
                deriveMessages(records)
                    .flatMap { it.parts }
                    .filterIsInstance<Part.ToolResult>()
                    .single()
                    .parts
                    .filterIsInstance<Part.Text>()
                    .first()
                    .text
            assertEquals(
                "已重新打开 com.tencent.mm，前台换成了另一个 App。" +
                    "这次没有确认它的进程已经重启（App 在别处还有任务，或者重启没有成功、没有确认），App 里原来的状态可能还在。",
                told,
            )
            assertEquals(2, harness.replay.checked)
            assertEquals(emptyList<String>(), harness.replay.mismatches)
        }
}
