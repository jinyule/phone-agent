package dev.phoneagent.core.tools

import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.screen.ScreenFormatter
import dev.phoneagent.core.testing.FakeContext
import dev.phoneagent.core.testing.FakeScreen
import dev.phoneagent.core.testing.Screens
import dev.phoneagent.core.testing.Screens.el
import dev.phoneagent.core.testing.call
import dev.phoneagent.core.testing.detail
import dev.phoneagent.core.testing.text
import dev.phoneagent.core.tool.ToolResult
import dev.phoneagent.core.tool.ToolStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    @Test
    fun `a text on a display with no window is neither there nor gone, and the result says it cannot be checked`() =
        runTest {
            val ended =
                listOf(
                    """{"condition":"disappear","text":"加载中","timeoutMs":1000}""",
                    """{"condition":"appear","text":"已完成","timeoutMs":1000}""",
                ).map { wait(it, FakeScreen(noWindow)).shown() }

            val page = formatter.page(noWindow, SnapshotDetail.BRIEF)
            assertEquals(List(2) { "ERROR met=false 这块屏没有可读的窗口，条件无法核实。\n$page" }, ended)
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
    fun `stable on a display with no window says the page is still unreadable and not to wait again`() =
        runTest {
            val settled = wait("""{"condition":"stable","timeoutMs":1000}""", FakeScreen(noWindow))

            val line = "画面已经稳定，但这块屏还是没有可读的窗口：不用再等了，按页面上的提示打开 App、请用户处理或者结束。"
            assertEquals("OK met=true $line\n" + formatter.page(noWindow, SnapshotDetail.BRIEF), settled.shown())
        }
}
