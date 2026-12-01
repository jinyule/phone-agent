package dev.phoneagent.core.tools

import dev.phoneagent.core.agent.withheld
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.Effect
import dev.phoneagent.core.ports.ActionOutcome.Status
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.screen.ScreenDiffer
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeCatalog
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.tool.FramedSnapshot
import dev.phoneagent.core.tool.ScreenForm
import dev.phoneagent.core.tool.Tool
import dev.phoneagent.core.tool.ToolContext
import dev.phoneagent.core.tool.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * A phase-1 result that shows a screen keeps exactly the presenter's text in a text of its own and
 * names it in `details` (`ToolResult.SCREEN_PART`, `SCREEN_FORM`); the tool's own lines and notes
 * are the other texts. The golden files show every case; these check the parts themselves.
 */
class ScreenPartTest {
    private val formatter = ScreenFormatter(lexicon = Screens.LEXICON)
    private val tools = PhaseOneTools.create(formatter).associateBy { it.def.name }
    private val blind =
        PhaseOneTools.create(ScreenFormatter(lexicon = Screens.LEXICON, vision = false)).associateBy { it.def.name }
    private val s12 = SnapshotId("s12")
    private val sent = Samples.chatWith(id = "s13", sent = "我：十点半")

    private suspend fun tap(outcome: ActionOutcome): ToolResult {
        val screen = FakeScreen().apply { onAct = { _, _ -> outcome } }
        return tools
            .getValue(
                "phone_tap",
            ).execute(call("phone_tap", """{"screen":"s12","ref":"e7"}"""), FakeContext(screen))
    }

    private suspend fun observe(
        ctx: ToolContext,
        args: String = """{"image":true}""",
        observing: Map<String, Tool> = tools,
    ): ToolResult = observing.getValue("phone_observe").execute(call("phone_observe", args), ctx)

    /** The texts of [result], and its screen part's index and form. */
    private fun parts(result: ToolResult) =
        Triple(result.content.map { (it as? Part.Text)?.text ?: "image" }, result.screenPart, result.screenForm)

    @Test
    fun `an action's line comes first and the presenter's text after it, as the screen part`() =
        runTest {
            val diff = ScreenDiffer().diff(Screens.CHAT, sent)
            val cases =
                listOf(
                    ActionOutcome(Status.Ok, Effect.CHANGED, sent, diff) to "已点击 @e7。",
                    ActionOutcome(Status.Failed("没点中"), Effect.UNKNOWN, sent) to
                        "没有做成：没点中。看一下现在的画面再决定下一步。",
                    ActionOutcome(Status.Refused("本 App 的窗口"), Effect.UNKNOWN, sent, diff) to
                        "手机拒绝了这个动作：本 App 的窗口。不要重试同一个动作，换个办法，或者 end_not_done。",
                    ActionOutcome(Status.Ok, Effect.UNKNOWN) to "已点击 @e7，但不确定有没有效果。",
                )
            for ((outcome, line) in cases) {
                val shown = formatter.afterAction(outcome, s12)
                assertEquals(Triple(listOf(line, shown.text), 1, shown.form), parts(tap(outcome)), "$outcome")
            }
            assertEquals(
                listOf(ScreenForm.DIFF, ScreenForm.PAGE, ScreenForm.DIFF, ScreenForm.NOTE),
                cases.map { tap(it.first).screenForm },
                "every form is reached",
            )
        }

    @Test
    fun `a stale ref shows the latest screen as a page after its line, or no screen part without one`() =
        runTest {
            val stale = Status.StaleRef(ActionOutcome.StaleReason.ROW_CHANGED)
            val hint = ActionOutcome.StaleReason.ROW_CHANGED.hint
            assertEquals(
                Triple(
                    listOf(
                        "编号过期了（$hint），这一步没有执行。下面是最新一屏，请用它的 screen 和编号：",
                        formatter.page(sent, SnapshotDetail.BRIEF),
                    ),
                    1,
                    ScreenForm.PAGE,
                ),
                parts(tap(ActionOutcome(stale, Effect.UNKNOWN, sent))),
            )
            val none = tap(ActionOutcome(stale, Effect.UNKNOWN))
            assertEquals(
                listOf("编号过期了（$hint），这一步没有执行。先 phone_observe 读最新一屏，再用新的 screen 和编号。"),
                parts(none).first,
            )
            assertNull(none.screenPart)
            assertNull(none.details?.get(ToolResult.SCREEN_FORM))
        }

    @Test
    fun `a launch shows the screen after it the same way`() =
        runTest {
            val screen = FakeScreen(Samples.chatInfo)
            val result =
                tools
                    .getValue("phone_launch")
                    .execute(
                        call("phone_launch", """{"app":"com.tencent.mm"}"""),
                        FakeContext(screen, apps = FakeCatalog(Samples.apps)),
                    )
            val page = formatter.page(Samples.chatInfo, SnapshotDetail.BRIEF)
            assertEquals(
                Triple(page, 1, ScreenForm.PAGE),
                parts(result).let { Triple(it.first[1], it.second, it.third) },
            )
        }

    @Test
    fun `an observation's page is the first part, and what it says of a frame comes after it`() =
        runTest {
            val sparse = Samples.sparse
            val page = formatter.page(sparse, SnapshotDetail.BRIEF)
            val secure = sparse.copy(id = SnapshotId("s31"), flags = setOf(ScreenFlag.SECURE))
            val hidden = sparse.withheld()
            val cases =
                listOf(
                    observe(FakeContext(FakeScreen(sparse))) to
                        listOf(page, "附图：带编号框的截图，框上的编号就是元素的 @e 编号。", "image"),
                    observe(
                        FakeContext(
                            FakeScreen(sparse).apply {
                                frame =
                                    Frame(byteArrayOf(1), "image/png", 1, 1, som = false)
                            },
                        ),
                    ) to
                        listOf(page, "附图：这张截图没有编号框，按坐标和上面的元素对照。", "image"),
                    observe(FakeContext(FakeScreen(sparse).apply { frame = null })) to listOf(page, "（截不到图）"),
                    observe(FakeContext(FakeScreen(sparse)), observing = blind) to
                        listOf(
                            ScreenFormatter(
                                lexicon = Screens.LEXICON,
                                vision = false,
                            ).page(sparse, SnapshotDetail.BRIEF),
                            "（当前模型不看图，没有附截图）",
                        ),
                    observe(FakeContext(FakeScreen(secure))) to
                        listOf(formatter.page(secure, SnapshotDetail.BRIEF), "（这一页禁止截屏，没有附截图）"),
                    observe(FakeContext(FakeScreen(Screens.CHAT)), args = "{}") to
                        listOf(formatter.page(Screens.CHAT, SnapshotDetail.BRIEF)),
                    observe(FakeContext(FakeScreen(hidden))) to listOf(formatter.page(hidden, SnapshotDetail.BRIEF)),
                    observe(
                        FakeContext(FakeScreen(sparse)).apply { framed = { _, _, _ -> FramedSnapshot(hidden, null) } },
                    ) to listOf(formatter.page(hidden, SnapshotDetail.BRIEF)),
                )
            for ((result, texts) in cases) {
                assertEquals(Triple(texts, 0, ScreenForm.PAGE), parts(result), texts.first())
            }
        }

    @Test
    fun `a wait's condition line comes first and the page after it`() =
        runTest {
            val result =
                tools
                    .getValue("phone_wait")
                    .execute(call("phone_wait", """{"condition":"stable"}"""), FakeContext(FakeScreen(Screens.CHAT)))
            val (texts, part, form) = parts(result)
            assertEquals(listOf(formatter.page(Screens.CHAT, SnapshotDetail.BRIEF)), texts.drop(1))
            assertEquals(1 to ScreenForm.PAGE, part to form)
            assertEquals(2, texts.size)
        }
}
