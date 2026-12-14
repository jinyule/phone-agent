package dev.phoneagent.core.replay

import dev.phoneagent.core.model.ModelProtocol
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.AppEntry
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.replay.AuthoredScenarios.followup
import dev.phoneagent.core.replay.AuthoredScenarios.model
import dev.phoneagent.core.screen.ScreenAnalyzer
import dev.phoneagent.core.testing.FakeChatModel.Companion.call
import dev.phoneagent.core.testing.PortTexts
import dev.phoneagent.core.testing.Screens.box
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.ScriptedScreen

/** The authored scenario of a swipe the main display samples more slowly (in [AuthoredScenarios.ALL]). */
internal object SampledSlowerScenario {
    /** The main display, the only one whose sampling the port compares. */
    private val main = SurfaceRef(0, SurfaceKind.MAIN)

    /** A gallery app; photos turn by a swipe, which no tap or scroll does. */
    private const val GALLERY = "com.example.gallery"

    /** How the main display takes touches, sampling a gesture's moves every [sampleMs] ms. */
    private fun touch(sampleMs: Int) = TouchSurface(1080, 2400, touchSlopPx = 22, longPressTimeoutMs = 400, sampleMs)

    /** The gallery showing photo [n] of 5 as [id], read when the display samples every [sampleMs] ms. */
    private fun photo(
        id: String,
        n: Int,
        sampleMs: Int,
    ): ScreenSnapshot =
        ScriptedScreen
            .snapshotOf(
                id,
                pkg = GALLERY,
                elements =
                    listOf(
                        el("e1", ElementRole.TEXT, "相册", box(400, 40, 600, 80)),
                        el("e2", ElementRole.IMAGE, "照片 $n/5", box(0, 200, 999, 800)),
                        el("e3", ElementRole.TEXT, "$n/5", box(450, 820, 550, 860)),
                    ),
            ).copy(surface = main, activity = "$GALLERY.ViewerActivity", touch = touch(sampleMs))

    /**
     * A photo on the main display turned by a swipe (no element to tap or list to scroll does it),
     * planned on a screen read while the display sampled a gesture's moves every 16 ms. By the time
     * it is made the display samples every 66 ms, so the swipe might press otherwise than the policy
     * judged: the port does not make it. The outcome is Failed with the port's reason
     * ([PortTexts.SAMPLED_SLOWER]) and its read back: the same photo, with the slower sampling in
     * its touch, and an empty diff against the planned screen. As that read is shown, the result
     * gives the reason and says nothing visible changed. The model swipes again, now judged on that
     * read, and the swipe is made.
     *
     * Guards the text of that failure in the request after it, as the app's port gives it (its
     * tests compare with [PortTexts]), and that the policy judges the second swipe on the read
     * back's sampling.
     */
    val SWIPE_SAMPLED_SLOWER: AuthoredScenario =
        AuthoredScenario(
            name = "swipe-sampled-slower",
            description =
                "A swipe to the next photo on the main display is not made: the display samples it more " +
                    "slowly than when read. Swiped again on the read back, it is made.",
            info = model("test-openai", "gpt-test", ModelProtocol.OPENAI_RESPONSES),
            stimuli = listOf(followup("看下一张照片")),
            replies = { model ->
                val next = """"x1":800,"y1":500,"x2":200,"y2":500,"durationMs":300"""
                model
                    .calls(call("c1", "phone_observe", """{"reason":"看看现在的屏幕"}"""))
                    .calls(call("c2", "phone_swipe", """{$next,"reason":"照片要左滑才能翻到下一张"}"""))
                    .calls(call("c3", "phone_swipe", """{$next,"reason":"上次没有滑成，画面没变，按现在这一屏再滑一次"}"""))
                    .answers("已经翻到第 2 张照片。")
            },
            screens = {
                val planned = photo("s1", 1, sampleMs = 16)
                val readBack = photo("s2", 1, sampleMs = 66)
                val notMade =
                    ActionOutcome(
                        ActionOutcome.Status.Failed(PortTexts.SAMPLED_SLOWER),
                        ActionOutcome.Effect.UNKNOWN,
                        readBack,
                        ScreenAnalyzer().diff(planned, readBack),
                    )
                ScriptedScreen(planned, photo("s3", 2, sampleMs = 66), surface = main).answers(notMade)
            },
            device =
                Device(
                    main,
                    widthPx = 1080,
                    heightPx = 2400,
                    densityDpi = 440,
                    apps = listOf(AppEntry(GALLERY, "相册", launchable = true)),
                ),
        )
}
