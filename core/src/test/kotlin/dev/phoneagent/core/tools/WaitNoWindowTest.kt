package dev.phoneagent.core.tools

import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.HandoffResult
import dev.phoneagent.core.ports.OcrLine
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeInteraction
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.testing.detail
import dev.phoneagent.core.testing.text
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * phone_wait on a display with no window to read ([ScreenFlag.NO_WINDOW], WP14 D PR1 r1 S1): a
 * text is not gone because nothing can be read, and a stable result says the page is still
 * unreadable.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaitNoWindowTest {
    private val formatter = ScreenFormatter(lexicon = Screens.LEXICON)
    private val noWindow: ScreenSnapshot =
        Screens.snapshot("s41", emptyList()).copy(
            pkg = null,
            activity = null,
            quality = TreeQuality.EMPTY,
            flags = setOf(ScreenFlag.NO_WINDOW),
        )
    private val loaded = Screens.snapshot("s21", listOf(el("e1", ElementRole.TEXT, "订单 已 完成")))

    private suspend fun wait(
        args: String,
        screen: FakeScreen,
    ): ToolResult =
        PhaseOneTools
            .create(formatter)
            .single { it.def.name == "phone_wait" }
            .execute(call("phone_wait", args), FakeContext(screen))

    private fun ToolResult.shown(): String = "$status met=${detail("met")} ${text()}"

    private companion object {
        const val HAND_OFF_FAILED =
            "先用 phone_observe 重读一次。若已等过且这次仍没有可读窗口，调用 end_not_done，cause 用 blocked，summary 说明卡在哪里。"
        const val PAGE_WAY_OUT = "交接不了，就调用 end_not_done，cause 用 blocked，summary 说明卡在哪里"
        const val UNCHECKED = "等了 1 秒，截止时这块屏没有可读的窗口，条件无法核实：按页面上的提示打开 App、请用户处理或者结束。"
    }

    @Test
    fun `a text on a display with no window is neither there nor gone, and the result says it cannot be checked`() =
        runTest {
            val ended =
                listOf(
                    """{"condition":"disappear","text":"加载中","timeoutMs":1000}""",
                    """{"condition":"appear","text":"已完成","timeoutMs":1000}""",
                ).map { wait(it, FakeScreen(noWindow)).shown() }

            val page = formatter.page(noWindow, SnapshotDetail.BRIEF)
            assertEquals(List(2) { "ERROR met=false $UNCHECKED\n$page" }, ended)
        }

    @Test
    fun `stable not met on a display with no window says it cannot be checked, not that the screen kept changing`() =
        runTest {
            // WP14 D PR1 r2 M3: changes all along (wp04 N1, C1), or none before reads that take
            // longer than the wait (Codex S1).
            val changing =
                FakeScreen(noWindow).apply {
                    onAwaitChange = {
                        delay(100)
                        true
                    }
                }
            val slow =
                FakeScreen(noWindow).apply {
                    onAwaitChange = { limit ->
                        delay(limit)
                        false
                    }
                    onSnapshot = {
                        delay(2_000)
                        noWindow
                    }
                }

            val took = ArrayList<Long>()
            val ended =
                listOf(changing, slow).map {
                    val start = currentTime
                    wait("""{"condition":"stable","timeoutMs":1000}""", it).also { took += currentTime - start }
                }

            val page = formatter.page(noWindow, SnapshotDetail.BRIEF)
            assertEquals(List(2) { "ERROR met=false $UNCHECKED\n$page" }, ended.map { it.shown() })
            assertEquals(listOf(1_000L, 3_000L), took)
        }

    @Test
    fun `disappear waits past a display with no window to a page read without the text`() =
        runTest {
            val screen = FakeScreen().apply { onSnapshot = { if (currentTime >= 1_000) loaded else noWindow } }

            val gone = wait("""{"condition":"disappear","text":"加载中"}""", screen)

            assertEquals(1_000, currentTime)
            assertEquals("OK met=true 等到了：「加载中」消失了。", gone.shown().lineSequence().first())
            assertEquals("s21", gone.detail("screen"))
        }

    @Test
    fun `a hand-off that fails after a stable wait on a display with no window says when to end`() =
        runTest {
            // WP14 D PR1 r3 T5 (Codex S2): the wait says not to wait again and to follow the page,
            // whose hand-off fails; its result does not only send the model back to observe.
            val screen = FakeScreen(noWindow)
            val context = FakeContext(screen, interaction = FakeInteraction(handoffResult = HandoffResult.FAILED))
            val tools = PhaseOneTools.create(formatter).associateBy { it.def.name }

            val waited = wait("""{"condition":"stable","timeoutMs":1000}""", screen)
            val handed = tools.getValue("hand_to_user").execute(call("hand_to_user", """{"kind":"other"}"""), context)

            assertEquals("OK met=true", "${waited.status} met=${waited.detail("met")}")
            assertEquals(
                "ERROR 切换屏幕失败：没能把 App 交到用户手上，用户没有接手。$HAND_OFF_FAILED",
                "${handed.status} ${handed.text()}",
            )
        }

    @Test
    fun `after a failed hand-off a read again with no window ends the turn with the fields the result names`() =
        runTest {
            // Wait, hand off (FAILED), observe, then end_not_done as the result and the page say:
            // cause blocked and a summary; cause alone is not enough.
            val context =
                FakeContext(FakeScreen(noWindow), interaction = FakeInteraction(handoffResult = HandoffResult.FAILED))
            val tools = PhaseOneTools.create(formatter).associateBy { it.def.name }

            suspend fun run(
                name: String,
                args: String,
            ): ToolResult = tools.getValue(name).execute(call(name, args), context)

            val waited = run("phone_wait", """{"condition":"stable","timeoutMs":1000}""")
            val handed = run("hand_to_user", """{"kind":"other"}""")
            val observed = run("phone_observe", """{"image":false}""")
            val bare = run("end_not_done", """{"cause":"blocked"}""")
            val ended = run("end_not_done", """{"cause":"blocked","summary":"画面一直没有可读的窗口，交接也没成功"}""")

            assertEquals(
                listOf(
                    "wait OK",
                    "hand-off ERROR, names the fields true",
                    "page names the fields true",
                    "cause alone INVALID_ARGS",
                    "ended EndTurn(reason=BLOCKED, summary=画面一直没有可读的窗口，交接也没成功)",
                ),
                listOf(
                    "wait ${waited.status}",
                    "hand-off ${handed.status}, names the fields ${handed.text().endsWith(HAND_OFF_FAILED)}",
                    "page names the fields ${observed.text().contains(PAGE_WAY_OUT)}",
                    "cause alone ${bare.status}",
                    "ended ${ended.control}",
                ),
            )
        }

    @Test
    fun `a text that appears in the OCR of a display with no window is waited for, not a stable screen`() =
        runTest {
            // WP14 D PR1 r3 T6 (Codex S3, wp04 N4): only stable says the screen settled there.
            val read = noWindow.copy(ocr = listOf(OcrLine("订单已完成", Bounds(100, 100, 600, 160))))

            val appeared = wait("""{"condition":"appear","text":"已完成","timeoutMs":1000}""", FakeScreen(read))

            assertEquals(
                "OK met=true 等到了：「已完成」出现了。\n" + formatter.page(read, SnapshotDetail.BRIEF),
                appeared.shown(),
            )
        }

    @Test
    fun `stable on a display with no window says the page is still unreadable and not to wait again`() =
        runTest {
            val settled = wait("""{"condition":"stable","timeoutMs":1000}""", FakeScreen(noWindow))

            val line = "画面已经稳定，但这块屏还是没有可读的窗口：不用再等了，按页面上的提示打开 App、请用户处理或者结束。"
            assertEquals("OK met=true $line\n" + formatter.page(noWindow, SnapshotDetail.BRIEF), settled.shown())
        }
}
