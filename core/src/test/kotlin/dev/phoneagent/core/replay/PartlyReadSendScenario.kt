package dev.phoneagent.core.replay

import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.replay.AuthoredScenarios.clickable
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of a send the port would not make on a window it read in part (in [AuthoredScenarios.ALL]). */
internal object PartlyReadSendScenario {
    /**
     * The chat with 测试甲, its draft 明天见 ready, all in window 1, as [id]; read in part when
     * [partly] (policy-rules.md §6.5: a send there asks at every level), else read in full.
     */
    private fun chat(
        id: String,
        partly: Boolean,
        draft: String? = "明天见",
    ): ScreenSnapshot =
        ScriptedScreen
            .snapshotOf(
                id,
                elements =
                    listOf(
                        el("e1", ElementRole.TEXT, "测试甲", box(400, 40, 600, 80)),
                        el(
                            "e2",
                            ElementRole.INPUT,
                            "发消息",
                            box(20, 900, 800, 960),
                            setOf(ElementState.EDITABLE, ElementState.FOCUSED),
                        ).copy(value = draft),
                        el("e3", ElementRole.BUTTON, "发送", box(820, 900, 999, 960), clickable),
                    ),
            ).copy(partialWindows = if (partly) setOf(1) else emptySet())

    /**
     * A send by ref on a chat whose window the port read in part: the rules ask the user even in
     * 自主, but before the card is shown the port says it would find the press stale (UNRELIABLE:
     * a fresh read cannot tell the button is still there), so no card is shown and the model gets
     * the stale result. It looks again, the chat is read in full, and the send it plans there
     * goes through without a card. Guards that the port's answer before a card is derived from
     * the log on replay (a stale result with no `tool/started`), and that no approval is asked
     * for a press the port would not make.
     */
    val SEND_PARTLY_READ_STALE: AuthoredScenario =
        AuthoredScenario(
            name = "send-partly-read-stale",
            description =
                "A send on a chat read in part is stale before its card is shown; the model looks again and " +
                    "sends on the chat read in full.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("把写好的草稿发给测试甲")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看聊天页"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s50","ref":"e3","reason":"发送草稿"}"""))
                    .calls(call("c3", "phone_observe", """{"reason":"发送按钮所在的窗口没读全，重新看一下"}"""))
                    .calls(call("c4", "phone_tap", """{"screen":"s51","ref":"e3","reason":"发送草稿"}"""))
                    .answers("草稿已经发给测试甲了。")
            },
            screens = {
                ScriptedScreen(
                    chat("s50", partly = true),
                    chat("s51", partly = false),
                    chat("s52", false, draft = null),
                ).apply { staleAnswers.addLast(StaleReason.UNRELIABLE) }
            },
            task = ScenarioTask(SecurityLevel.AUTONOMOUS, unattended = false),
        )
}
