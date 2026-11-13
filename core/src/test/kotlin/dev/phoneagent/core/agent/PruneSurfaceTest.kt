package dev.phoneagent.core.agent

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.screen.ScreenDiffer
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.session.JudgmentOutcome
import dev.phoneagent.core.session.JudgmentPurpose
import dev.phoneagent.core.session.ScreenJudged
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.ToolResultRecorded
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Golden
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tools.PhaseOneTools
import dev.phoneagent.core.tools.Samples
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * What the model reads where pruning removed something (AGENTS.md §5): the placeholders, and
 * phase-1 results as the tools give them before and after a prune.
 */
class PruneSurfaceTest {
    private val tools = PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON)).associateBy { it.def.name }

    @Test
    fun `the default placeholders`() {
        val texts = PruneTexts()
        LoopGolden.assertMatches(
            "prune-texts.expected.txt",
            "imageOmitted: ${texts.imageOmitted}\nscreenOmitted: ${texts.screenOmitted}",
        )
    }

    private suspend fun observe(
        screen: FakeScreen,
        args: String = """{"image":true}""",
    ): ToolResult = tools.getValue("phone_observe").execute(call("phone_observe", args), FakeContext(screen))

    private suspend fun refusedTap(): ToolResult {
        val after = Samples.chatWith("s13", sent = "我：十点半")
        val outcome =
            ActionOutcome(
                ActionOutcome.Status.Refused("本 App 的窗口"),
                ActionOutcome.Effect.UNKNOWN,
                after,
                ScreenDiffer().diff(Screens.CHAT, after),
            )
        val screen = FakeScreen().apply { onAct = { _, _ -> outcome } }
        return tools
            .getValue(
                "phone_tap",
            ).execute(call("phone_tap", """{"screen":"s12","ref":"e10"}"""), FakeContext(screen))
    }

    /**
     * [results] in a log, each read shown to the model, pruned as [config] keeps: each changed one
     * before and after.
     */
    private fun pruned(
        title: String,
        config: PruneConfig,
        vararg results: ToolResult,
    ): String {
        val events =
            results.withIndex().flatMap { (index, result) ->
                val call = ToolCallId("c${index + 1}")
                val judged =
                    ScreenJudged(call, SnapshotId(shownBy(result)!!), JudgmentPurpose.TOOL, JudgmentOutcome.SHOWN)
                listOf<SessionEvent>(judged, ToolResultRecorded(call, "t", result))
            }
        val records = events.mapIndexed { index, event -> SessionRecord(index + 1L, 0, event) }
        val byCall = records.associate { record -> record.seq to (record.event as? ToolResultRecorded) }
        val shown =
            resultPrunes(records, config).joinToString("\n\n") { prune ->
                val recorded = byCall.getValue(prune.seq)!!
                "### ${recorded.callId.value} before\n${surface(recorded.result.content, recorded.result)}\n" +
                    "### ${recorded.callId.value} after\n${surface(prune.parts, null)}"
            }
        return "## $title (keepImages ${config.keepImages}, keepScreens ${config.keepScreens})\n\n$shown"
    }

    /** [parts] as the result golden files show them; the screen part named when [result] says which. */
    private fun surface(
        parts: List<Part>,
        result: ToolResult?,
    ): String =
        parts.withIndex().joinToString("\n") { (index, part) ->
            val kind =
                when {
                    index == result?.screenPart -> "screen (${result.screenForm?.value})"
                    part is Part.Image -> "image"
                    else -> "text"
                }
            val body =
                (part as? Part.Text)?.text ?: (part as Part.Image).let { "[图片 ${it.mime} ${it.width}x${it.height}]" }
            "--- part ${index + 1}: $kind ---\n$body"
        }

    @Test
    fun `results before and after a prune`() =
        runTest {
            val first = observe(FakeScreen(Screens.CHAT))
            val second = observe(FakeScreen(Samples.chatWith("s13", sent = "我：十点半")))
            val imageOnly =
                pruned(
                    "an old screenshot, its page still kept",
                    PruneConfig(keepImages = 1, keepScreens = 2),
                    first,
                    second,
                )
            val later = observe(FakeScreen(Samples.chatWith("s14", sent = "我：十点半")), args = "{}")
            val screens =
                pruned("old screens", PruneConfig(keepImages = 1, keepScreens = 1), first, refusedTap(), later)
            Golden.assertMatches("results/pruned.expected.txt", "$imageOnly\n\n=====\n\n$screens")
        }
}
