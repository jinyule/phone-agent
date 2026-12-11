package dev.phoneagent.core.replay

import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.replay.AuthoredScenarios.SHOP
import dev.phoneagent.core.replay.AuthoredScenarios.clickable
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.replay.AuthoredScenarios.shopDevice
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of a call judged again just before its action is made (in [AuthoredScenarios.ALL]). */
internal object RejudgedScenario {
    /**
     * A tap judged on one screen and made on another (phase1 §3.8 "执行前重新裁定"): planned on the
     * shop's order page, where its button reads 查看订单 (allowed), it is made on the port's read
     * where the same button reads 立即支付 (SPEND, would ask). Not made: stale (REJUDGED) with that
     * read as the screen after, without asking the user. The model taps again on that screen; the
     * payment now asks with its amount and is rejected. Guards `policy/rejudged`, its replay, and
     * that a call judged otherwise at execution reaches the device only through a new call.
     */
    val REJUDGED_BEFORE_TAP: AuthoredScenario =
        AuthoredScenario(
            name = "rejudged-before-tap",
            description =
                "A tap allowed on one page is judged again on the page it is made on, which pays: not made; " +
                    "tapped again, it asks and is rejected.",
            info = model("test-anthropic", "claude-test", ModelProtocol.ANTHROPIC_MESSAGES),
            stimuli = listOf(followup("看看订单"), Stimulus.Answer(1, UserReply.Reject)),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看订单页"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s30","ref":"e9","reason":"查看订单"}"""))
                    .calls(call("c3", "phone_tap", """{"screen":"s31","ref":"e9","reason":"查看订单"}"""))
                    .answers("这一步现在是付款，你没有同意，我没有付款。")
            },
            screens = {
                val order = { id: String, button: String ->
                    ScriptedScreen.snapshotOf(
                        id,
                        pkg = SHOP,
                        elements =
                            listOf(
                                el("e1", ElementRole.TEXT, "订单", box(400, 40, 600, 80)),
                                el("e9", ElementRole.BUTTON, button, box(600, 900, 980, 980), clickable),
                            ),
                    )
                }
                ScriptedScreen(order("s30", "查看订单")).also { it.reads += order("s31", "立即支付 ¥59.80") }
            },
            device = shopDevice,
        )
}
