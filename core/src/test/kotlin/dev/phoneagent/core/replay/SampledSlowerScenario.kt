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
import dev.phoneagent.core.screen.ScreenAnalyzer
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.PortTexts
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.Screens.under
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of a swipe the main display samples more slowly (in [AuthoredScenarios.ALL]). */
internal object SampledSlowerScenario {
    /** The main display, the only one whose sampling the port compares. */
    private val main = SurfaceRef(0, SurfaceKind.MAIN)

    /** WeChat's list of chats as [id], showing [names] from the top. */
    private fun chats(
        id: String,
        vararg names: String,
    ): ScreenSnapshot =
        ScriptedScreen
            .snapshotOf(
                id,
                pkg = "com.tencent.mm",
                elements =
                    listOf(
                        el("e1", ElementRole.TEXT, "微信", box(400, 40, 600, 80)),
                        el("e2", ElementRole.LIST, "会话列表", box(0, 100, 999, 900), setOf(ElementState.SCROLLABLE)),
                    ) +
                        names.mapIndexed { row, name ->
                            val top = 120 + row * 110
                            val bounds = box(0, top, 999, top + 100)
                            el(
                                "e${row + 3}",
                                ElementRole.CONTAINER,
                                name,
                                bounds,
                                setOf(ElementState.CLICKABLE),
                            ).under("e2")
                        },
            ).copy(surface = main, activity = "com.tencent.mm.ui.LauncherUI")

    /**
     * A swipe up WeChat's list on the main display: the port does not make it because the display
     * now sends a swipe's moves more slowly than when the screen was read, so the swipe might press
     * otherwise than the policy judged. The outcome is Failed with the port's reason
     * ([PortTexts.SAMPLED_SLOWER]) and its read back, unchanged; as that read is shown, the result
     * gives the reason to the model. The model swipes again on that read, and the swipe is made.
     *
     * Guards the text of that failure in the request after it, as the app's port gives it (its
     * tests compare with [PortTexts]).
     */
    val SWIPE_SAMPLED_SLOWER: AuthoredScenario =
        AuthoredScenario(
            name = "swipe-sampled-slower",
            description =
                "A swipe up the list of chats on the main display is not made: the display samples it more " +
                    "slowly than when read. Swiped again, it is made.",
            info = model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli = listOf(followup("往下翻翻会话列表")),
            replies = { model ->
                val swipe = """{"x1":500,"y1":800,"x2":500,"y2":300,"durationMs":300,"reason":"往下翻会话列表"}"""
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                    .calls(call("c2", "phone_swipe", swipe))
                    .calls(call("c3", "phone_swipe", swipe))
                    .answers("已经往下翻了会话列表，现在能看到王五和赵六。")
            },
            screens = {
                val top = chats("s1", "张三", "李四")
                val readBack = chats("s2", "张三", "李四")
                val notMade =
                    ActionOutcome(
                        ActionOutcome.Status.Failed(PortTexts.SAMPLED_SLOWER),
                        ActionOutcome.Effect.UNKNOWN,
                        readBack,
                        ScreenAnalyzer().diff(top, readBack),
                    )
                ScriptedScreen(top, chats("s3", "王五", "赵六"), surface = main).answers(notMade)
            },
            device =
                Device(
                    main,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 440,
                    apps = listOf(AppEntry("com.tencent.mm", "微信", launchable = true)),
                ),
        )
}
