package dev.phoneagent.core.replay

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import kotlinx.coroutines.delay

internal object WaitScenario {
    /** A withheld page gives way to a visible page too late to confirm a full quiet period. */
    val STABLE_AFTER_WITHHOLDING: AuthoredScenario =
        AuthoredScenario(
            name = "stable-after-withholding",
            description = "A stable wait sees a withheld page, then times out just after a visible page appears.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("等画面稳定再告诉我。")),
            replies = { model ->
                model
                    .calls(call("c1", "phone_wait", """{"condition":"stable","timeoutMs":2000,"reason":"等待画面稳定"}"""))
                    .answers("画面已经恢复显示，等待结束前还没能确认它稳定。")
            },
            screens = {
                val hidden =
                    Screens
                        .snapshot("s1", listOf(el("e1", ElementRole.TEXT, "示例页面", box(10, 20, 100, 60))))
                        .copy(pkg = "com.icbc", activity = "com.icbc.ExampleActivity")
                FakeScreen(hidden).apply {
                    var waited = false
                    onAwaitChange = { quietMs ->
                        if (!waited) {
                            delay(quietMs)
                            waited = true
                            false
                        } else if (current == hidden) {
                            delay(700)
                            current = Screens.CHAT.copy(id = SnapshotId("s2"))
                            true
                        } else {
                            delay(quietMs)
                            false
                        }
                    }
                }
            },
        )
}
