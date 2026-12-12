package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.replay.AuthoredScenarios.clickable
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of a send the policy cannot check (in [AuthoredScenarios.ALL]). */
internal object UnverifiableSendScenario {
    /**
     * A send on a chat drawn where the accessibility tree does not reach (policy-rules.md §6.5): the
     * page reads sparsely and has no draft field, so what the tap sends cannot be bound. In 自主,
     * which asks for no send, it asks anyway with a card marked unverifiable; the user approves,
     * the re-read screen S' cannot be bound either and has the same card (Allow), and the port's
     * read before the tap too. Guards the mark in `policy/verdict` and `approval/asked`, and that
     * an approved unverifiable send runs.
     */
    val SEND_UNVERIFIABLE_APPROVED: AuthoredScenario =
        AuthoredScenario(
            name = "send-unverifiable-approved",
            description =
                "A send on a chat the screen reader cannot see into asks in 自主 with a card saying it " +
                    "cannot be checked; approved, it runs.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("把聊天里写好的草稿发出去"), Stimulus.Answer(1, UserReply.Approve)),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看聊天页"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s40","ref":"e3","reason":"发送草稿"}"""))
                    .answers("草稿已经发出去了。")
            },
            screens = {
                val drawn = { id: String ->
                    ScriptedScreen.snapshotOf(
                        id,
                        elements =
                            listOf(
                                el("e1", ElementRole.TEXT, "测试甲", box(400, 40, 600, 80)),
                                el("e2", ElementRole.IMAGE, null, box(0, 100, 999, 880)),
                                el("e3", ElementRole.BUTTON, "发送", box(820, 900, 999, 960), clickable),
                            ),
                    )
                }
                ScriptedScreen(drawn("s40"), drawn("s41"), drawn("s42"))
            },
            task = ScenarioTask(SecurityLevel.AUTONOMOUS, unattended = false),
        )
}
