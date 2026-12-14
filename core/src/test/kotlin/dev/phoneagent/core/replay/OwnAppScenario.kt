package dev.phoneagent.core.replay

import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.PortTexts
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.under
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of this app's own screens, refused by policy and port (in [AuthoredScenarios.ALL]). */
internal object OwnAppScenario {
    /** What the user asked, on this app's page too. */
    private const val TASK = "打开微信"

    /** The main display: the screen the user started the task on, this app in front. */
    private val main = SurfaceRef(0, SurfaceKind.MAIN)

    /** This app's chat page with the task the user just gave, as [id]. */
    private fun ownChat(id: String): ScreenSnapshot =
        ScriptedScreen
            .snapshotOf(
                id,
                pkg = "dev.phoneagent",
                elements =
                    listOf(
                        el("e1", ElementRole.TEXT, "PhoneAgent", box(400, 40, 600, 80)),
                        el("e2", ElementRole.TEXT, TASK, box(300, 300, 960, 360)),
                        el("e3", ElementRole.BUTTON, "停止", box(800, 920, 980, 980), setOf(ElementState.CLICKABLE)),
                    ),
            ).copy(surface = main)

    /** WeChat's list of chats, as [id]. */
    private fun chats(id: String): ScreenSnapshot =
        ScriptedScreen
            .snapshotOf(
                id,
                pkg = "com.tencent.mm",
                elements =
                    listOf(
                        el("e1", ElementRole.TEXT, "微信", box(400, 40, 600, 80)),
                        el("e2", ElementRole.LIST, "会话列表", box(0, 100, 999, 900), setOf(ElementState.SCROLLABLE)),
                        el("e3", ElementRole.CONTAINER, "张三", box(0, 120, 999, 220), setOf(ElementState.CLICKABLE))
                            .under("e2"),
                        el("e4", ElementRole.CONTAINER, "李四", box(0, 230, 999, 330), setOf(ElementState.CLICKABLE))
                            .under("e2"),
                    ),
            ).copy(surface = main, activity = "com.tencent.mm.ui.LauncherUI")

    /**
     * A task on the main display, started from this app's own chat page (phase1 §6, the own app):
     * - the model observes: the page is withheld, and the judgment's hint (`hard.own_app`) points
     *   to phone_launch or the user;
     * - it taps a point there anyway: the policy refuses it (`hard.own_app`) with the same hint,
     *   before the device is touched;
     * - it presses back, which the policy leaves to the port (BACK and HOME are allowed whatever
     *   app is in front; ENTER is still judged by the screen and its focus): the port refuses it,
     *   as this app's window is in front ([PortTexts.OWN_SCREENS]), with no screen after, so the
     *   result withholds the port's reason and tells the model to observe;
     * - it follows the hint and launches WeChat (allowed, NEW_APP), then answers.
     *
     * Guards the text the model reads for this app's own screen at each place: the withheld
     * page's hint, the policy's refusal and the port's refusal (whose reason stays in the log, as
     * the app's port gives it: its tests compare with [PortTexts]).
     */
    val OWN_APP_REFUSED: AuthoredScenario =
        AuthoredScenario(
            name = "own-app-refused",
            description =
                "On this app's own page a tap is refused by the policy and back by the port; " +
                    "the model launches WeChat as the hint says.",
            info = model("test-chat", "chat-test", ModelProtocol.OPENAI_CHAT_COMPLETIONS),
            stimuli = listOf(followup(TASK)),
            replies = { model ->
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                    .calls(call("c2", "phone_tap", """{"screen":"s1","x":60,"y":60,"reason":"点左上角返回"}"""))
                    .calls(call("c3", "phone_key", """{"key":"back","reason":"离开当前界面"}"""))
                    .calls(call("c4", "phone_launch", """{"app":"com.tencent.mm","reason":"按提示用 phone_launch 打开微信"}"""))
                    .answers("已经打开了微信。")
            },
            screens = {
                val refused =
                    ActionOutcome(ActionOutcome.Status.Refused(PortTexts.OWN_SCREENS), ActionOutcome.Effect.UNKNOWN)
                val launched =
                    ActionOutcome(ActionOutcome.Status.Ok, ActionOutcome.Effect.NEW_APP, after = chats("s2"))
                ScriptedScreen(ownChat("s1"), surface = main).answers(refused).answers(launched)
            },
            device =
                Device(
                    main,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 440,
                    apps =
                        listOf(
                            AppEntry("com.tencent.mm", "微信", launchable = true),
                            AppEntry("dev.phoneagent", "PhoneAgent", launchable = true),
                        ),
                ),
        )
}
