package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.LaunchRefusal
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.session.ScreenActed
import dev.phoneagent.core.session.ScreenLaunched
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeChatModel
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.ScriptedScreen
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import dev.phoneagent.core.tools.PhaseOneTools
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A launch the port refuses for a known kind of reason, with no screen read back, through the
 * real tool and loop: the next model request tells each kind in its own words (no screen was shown,
 * yet nothing is withheld, as the status carries no free text), and the result it carries is the
 * one the log recorded. An action the port answers with such a refusal broke `ScreenPort.act`:
 * the next request tells it as a failure whose reason is withheld, with no launch guidance, while
 * the log keeps what the port returned.
 */
private const val LINK = """{"link":"https://example.com/a","reason":"open it"}"""

class LaunchRefusalLoopTest {
    @Test
    fun `the next request tells each kind of refused launch apart`() =
        runTest {
            val wrong = ArrayList<String>()
            for (reason in LaunchRefusal.entries) {
                val refused = ActionOutcome(ActionOutcome.Status.LaunchRefused(reason), ActionOutcome.Effect.UNKNOWN)
                val screen =
                    object : ScreenPort by ScriptedScreen(ScriptedScreen.snapshotOf("s1")) {
                        override suspend fun launch(target: LaunchTarget): ActionOutcome = refused
                    }
                val model =
                    FakeChatModel()
                        .calls(call("c-$reason", "phone_launch", LINK))
                        .answers("done")
                val harness = LoopHarness(this, model, PhaseOneTools.create(ScreenFormatter()), screen = screen)
                val loop = harness.start()
                loop.followup(text("Open the page."))
                loop.awaitPhase(Phase.Done)
                val events = harness.events()
                val recorded = events.only<ToolResultRecorded>().single()
                val sent =
                    model.requests
                        .last()
                        .messages
                        .flatMap { it.parts }
                        .filterIsInstance<Part.ToolResult>()
                        .single()
                val first = (sent.parts.first() as? Part.Text)?.text
                val problems =
                    listOfNotNull(
                        "logged ${events.only<ScreenLaunched>().single().outcome}"
                            .takeIf { events.only<ScreenLaunched>().single().outcome != refused },
                        "not rebuilt from the log".takeIf { recorded.result.toPart(recorded.callId) != sent },
                        "status ${recorded.result.status}".takeIf { recorded.result.status != ToolStatus.REFUSED },
                        "has a screen".takeIf { recorded.result.details?.containsKey(ToolResult.SCREEN) == true },
                        "text: $first".takeIf { first?.startsWith("手机拒绝打开它：${reason.hint}。") != true },
                    )
                if (problems.isNotEmpty()) wrong += "$reason: ${problems.joinToString("; ")}"
            }

            assertEquals(emptyList<String>(), wrong)
        }

    @Test
    fun `an action the port answers with a refused launch is told as a failure whose reason is withheld`() =
        runTest {
            val reasonWithheld = LoopTexts().reasonWithheld
            val wrong = ArrayList<String>()
            for (after in listOf(null, ScriptedScreen.snapshotOf("s2"))) {
                val refused =
                    ActionOutcome(
                        ActionOutcome.Status.LaunchRefused(LaunchRefusal.TASK_ELSEWHERE),
                        ActionOutcome.Effect.UNKNOWN,
                        after,
                    )
                val screen =
                    object : ScreenPort by ScriptedScreen(ScriptedScreen.snapshotOf("s1")) {
                        override suspend fun act(
                            action: UiAction,
                            on: SnapshotId?,
                            judged: SnapshotId?,
                            check: ActionCheck,
                        ): ActionOutcome = refused
                    }
                val model =
                    FakeChatModel()
                        .calls(call("c1", "phone_key", """{"key":"back","reason":"go back"}"""))
                        .answers("done")
                val harness = LoopHarness(this, model, PhaseOneTools.create(ScreenFormatter()), screen = screen)
                val loop = harness.start()
                loop.followup(text("Go back."))
                loop.awaitPhase(Phase.Done)
                val events = harness.events()
                val recorded = events.only<ToolResultRecorded>().single()
                val sent =
                    model.requests
                        .last()
                        .messages
                        .flatMap { it.parts }
                        .filterIsInstance<Part.ToolResult>()
                        .single()
                val text = sent.parts.filterIsInstance<Part.Text>().joinToString("\n") { it.text }
                val details = recorded.result.details
                val problems =
                    listOfNotNull(
                        "logged ${events.only<ScreenActed>().single().outcome}"
                            .takeIf { events.only<ScreenActed>().single().outcome != refused },
                        "not rebuilt from the log".takeIf { recorded.result.toPart(recorded.callId) != sent },
                        "status ${recorded.result.status}".takeIf { recorded.result.status != ToolStatus.ERROR },
                        "outcome ${details?.get("outcome")}"
                            .takeIf { details?.get("outcome") != JsonPrimitive("failed") },
                        "launchRefusal in details".takeIf { details?.containsKey("launchRefusal") != false },
                        "screen ${details?.get(ToolResult.SCREEN)}"
                            .takeIf { details?.containsKey(ToolResult.SCREEN) != (after != null) },
                        "text: $text".takeIf {
                            !text.startsWith("没有做成：$reasonWithheld。") ||
                                "手机拒绝打开它" in text ||
                                "ask_user" in text ||
                                "最近任务" in text
                        },
                    )
                if (problems.isNotEmpty()) wrong += "read-back ${after?.id}: ${problems.joinToString("; ")}"
            }

            assertEquals(emptyList<String>(), wrong)
        }
}
