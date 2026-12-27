package dev.phoneagent.core.replay

import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.under
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of a link to a page its app keeps to itself (in [AuthoredScenarios.ALL]). */
internal object LaunchRefusedScenario {
    private const val MAIL = "com.example.mail"

    /** The mail app's inbox, as [id]. */
    private fun inbox(id: String): ScreenSnapshot =
        ScriptedScreen
            .snapshotOf(
                id,
                pkg = MAIL,
                elements =
                    listOf(
                        el("e1", ElementRole.TEXT, "收件箱", box(400, 40, 600, 80)),
                        el("e2", ElementRole.LIST, "邮件列表", box(0, 100, 999, 900), setOf(ElementState.SCROLLABLE)),
                        el("e3", ElementRole.CONTAINER, "测试邮件一", box(0, 120, 999, 220), setOf(ElementState.CLICKABLE))
                            .under("e2"),
                    ),
            ).copy(activity = "$MAIL.InboxActivity")

    /**
     * On the background display, the model opens a link whose page its app does not let other apps
     * open: the port refuses it by kind (`LaunchRefused(NOT_EXPORTED)`), with no screen read back.
     * The result names the kind in fixed words, though no screen was shown, and tells the model to
     * open the app with phone_launch and go to the page from there; the model does so, and answers.
     *
     * Guards the text the model reads for a refused launch through the log, the replayed port and
     * the requests rebuilt from the log (the app's tests pin which helper answer gives which kind).
     */
    val LAUNCH_REFUSED_PAGE: AuthoredScenario =
        AuthoredScenario(
            name = "launch-refused-page",
            description =
                "A link to a page its app keeps to itself is refused by kind; the model opens the app as " +
                    "the result says.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup("打开 https://mail.example.com/inbox 看收件箱")),
            replies = { model ->
                model
                    .calls(
                        call("c1", "phone_launch", """{"link":"https://mail.example.com/inbox","reason":"打开收件箱链接"}"""),
                    ).calls(call("c2", "phone_launch", """{"app":"$MAIL","reason":"按提示先打开邮件 App"}"""))
                    .answers("链接不能直接打开，已经打开了邮件 App 的收件箱。")
            },
            screens = {
                val refused =
                    ActionOutcome(
                        ActionOutcome.Status.LaunchRefused(ActionOutcome.LaunchRefusal.NOT_EXPORTED),
                        ActionOutcome.Effect.UNKNOWN,
                    )
                val opened = ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.NEW_APP, after = inbox("s2"))
                ScriptedScreen(
                    ScriptedScreen.snapshotOf("s1", pkg = "com.example.launcher"),
                ).answers(refused).answers(opened)
            },
            device =
                Device(
                    ScriptedScreen.SURFACE,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 440,
                    apps = listOf(AppEntry(MAIL, "测试邮件", launchable = true)),
                ),
        )
}
