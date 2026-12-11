package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A touch planned on one page of a window and made once the page around the element at the point
 * changed, that element saying all it said, its pixels the same: the change gives it a new ref,
 * the check takes an element only by the pairing, and the touch is not made (MOVED). The policy
 * reads the page around the point too (whether it is a checkout or a payment password sheet, a
 * dialog's message, a captcha's instruction, a field in the same row, the field in focus, a
 * total), so the element alone does not tell what the policy judged. Where only digits changed
 * in the window's labels (a clock, a total, a record number), the element is found once they are
 * left out, and the port asks its check with `TouchMatch.DIGITS_ONLY` instead: the check here
 * takes only exact matches (REJUDGED), and the policy refuses all but a plain read or navigation
 * so found (`RejudgeTouchTest`). Each at both details, at a point, and at the center of an element
 * taking no click.
 */
@RunWith(AndroidJUnit4::class)
class PageChangeTouchTest {
    private val host = FakeHost()

    private val moved = List(2) { ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0 }
    private val rejudged = List(2) { ActionOutcome.Status.StaleRef(StaleReason.REJUDGED) to 0 }

    /** The point (500, 300), made at the pixel (500, 601), on [box]. */
    private val point = Target.Point(500, 300)
    private val box = Rect(200, 550, 800, 650)

    /** The point (500, 900), made at the pixel (500, 1801), on [bar]. */
    private val bottom = Target.Point(500, 900)
    private val bar = Rect(100, 1700, 900, 1900)

    /** What a display shows: [nodes] in the app's window, below [over]. */
    private class Page(
        val nodes: List<AccessibilityNodeInfo>,
        val over: List<AccessibilityWindowInfo> = emptyList(),
    )

    private fun text(
        said: String,
        bounds: Rect = Rect(100, 100, 900, 170),
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    private fun clock(time: String): AccessibilityNodeInfo = text(time, Rect(100, 1200, 900, 1270))

    /** A view taking touches without saying so, [id] at [bounds]. */
    private fun view(
        id: String,
        bounds: Rect,
    ): AccessibilityNodeInfo = node("android.view.View", bounds) { viewIdResourceName = "$APP:id/$id" }

    /** A window over the whole display above the app's, holding [nodes]. */
    private fun over(vararg nodes: AccessibilityNodeInfo): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels).with(*nodes), id = 2, layer = 2)

    /**
     * Plans a tap at [target] (as it is on the planned screen) on [planned], shows [acted] and taps:
     * the status and the strokes made, for a plan read at each detail.
     */
    private suspend fun TestScope.tap(
        planned: () -> Page,
        acted: () -> Page,
        target: (ScreenSnapshot) -> Target = { point },
    ): List<Pair<ActionOutcome.Status, Int>> =
        SnapshotDetail.entries.map { detail ->
            host.gestures.clear()
            val port = mainPort(host)
            val before = planned()
            host.show(*before.nodes.toTypedArray(), extra = before.over)
            val shot = port.snapshot(SnapshotOptions(detail = detail))
            val after = acted()
            host.show(*after.nodes.toTypedArray(), extra = after.over)

            port.act(UiAction.Tap(target(shot)), shot.id, shot.id).status to host.gestures.size
        }

    /** As [tap], at [point] on pages of the app's window alone. */
    private suspend fun TestScope.tapOn(
        planned: () -> List<AccessibilityNodeInfo>,
        acted: () -> List<AccessibilityNodeInfo>,
        at: Target.Point = point,
    ): List<Pair<ActionOutcome.Status, Int>> = tap({ Page(planned()) }, { Page(acted()) }) { at }

    @Test
    fun aGenericButtonIsNotTappedOnceThePageAroundItAsksToPay() =
        runTest {
            val ok = { button("确定", box, viewId = "continue") }

            assertEquals(moved, tapOn({ listOf(text("继续浏览"), ok()) }, { listOf(text("确认支付"), ok()) }))
        }

    @Test
    fun aButtonKeptAtTheBottomIsNotTappedOnceTheWizardReachesTheCheckout() =
        runTest {
            val next = { button("继续", bar, viewId = "next") }
            val seen =
                tapOn(
                    { listOf(text("选择收货地址"), next()) },
                    { listOf(text("确认订单"), text("合计 ¥128.00", Rect(0, 1500, 1000, 1600)), next()) },
                    bottom,
                )

            assertEquals(moved, seen)
        }

    @Test
    fun aDialogsOkIsNotTappedOnceItsMessageAsksToDeleteEverything() =
        runTest {
            val dialog = { message: String ->
                listOf(
                    text(message, Rect(100, 1300, 900, 1400)),
                    button("取消", Rect(100, 1700, 480, 1900)),
                    button("确定", Rect(520, 1700, 900, 1900)),
                )
            }

            assertEquals(moved, tapOn({ dialog("保存草稿？") }, { dialog("删除全部聊天记录？") }, Target.Point(700, 900)))
        }

    @Test
    fun aBlankIconIsNotTappedOnceThePageBecomesACheckout() =
        runTest {
            val icon = {
                node("android.widget.ImageButton", bar) {
                    isClickable = true
                    viewIdResourceName = "$APP:id/go"
                }
            }

            assertEquals(moved, tapOn({ listOf(text("选择收货地址"), icon()) }, { listOf(text("确认订单"), icon()) }, bottom))
        }

    @Test
    fun aKeypadKeyIsNotTappedOnceTheSheetAsksForThePaymentPassword() =
        runTest {
            val five = { button("5", Rect(400, 1700, 600, 1900), viewId = "key_5") }

            assertEquals(moved, tapOn({ listOf(text("输入金额"), five()) }, { listOf(text("请输入支付密码"), five()) }, bottom))
        }

    @Test
    fun aViewTakingTouchesWithoutSayingSoIsNotTappedOnceThePageBecomesACheckout() =
        runTest {
            // Judged in the stead of an element taking the touch.
            val pane = { view("pane", Rect(0, 1650, 1000, 1990)) }

            assertEquals(moved, tapOn({ listOf(text("选择收货地址"), pane()) }, { listOf(text("确认订单"), pane()) }, bottom))
        }

    @Test
    fun aCanvasIsNotTappedOnceThePageAsksToSolveACaptcha() =
        runTest {
            // Judged in the stead of an element taking the touch; the policy hands a captcha over.
            val panel = { view("panel", Rect(100, 350, 900, 1300)) }

            assertEquals(moved, tapOn({ listOf(text("继续浏览"), panel()) }, { listOf(text("请按顺序点击"), panel()) }))
        }

    @Test
    fun aRefsCenterIsNotTouchedOnceTheWindowOverItAsksToPay() =
        runTest {
            // The ref is a label of the app's window, kept across the change; its center lies on
            // the button of the window over it, whose title changed.
            val page = { title: String ->
                val anchor =
                    node("android.widget.TextView", box) {
                        text = "Preview"
                        viewIdResourceName = "$APP:id/anchor"
                    }
                Page(listOf(anchor), listOf(over(text(title), button("确定", box, viewId = "continue"))))
            }
            val ref = { shot: ScreenSnapshot -> Target.Ref(shot.elements.single { it.resourceId == "anchor" }.ref) }

            assertEquals(moved, tap({ page("继续浏览") }, { page("确认支付") }, ref))
        }

    @Test
    fun aClearIsNotTappedOnceTheFieldInItsRowMovedAwayWhileAClockTicks() =
        runTest {
            val clear = Rect(480, 550, 530, 650)
            val page = { near: Boolean ->
                val field =
                    node("android.widget.EditText", if (near) Rect(100, 550, 470, 650) else Rect(100, 750, 470, 850)) {
                        text = "Draft"
                        isEditable = true
                    }
                listOf(clock(if (near) "00:01" else "00:02"), field, button("清空", clear, viewId = "target_button"))
            }

            // Found once the clock's digits are left out.
            assertEquals(rejudged, tapOn({ page(true) }, { page(false) }))
        }

    @Test
    fun aSendIsNotTappedOnceTheFocusMovedToAnotherDraftWhileAClockTicks() =
        runTest {
            val page = { first: Boolean ->
                val draft = { said: String, bounds: Rect, focused: Boolean ->
                    node("android.widget.EditText", bounds) {
                        text = said
                        isEditable = true
                        isFocused = focused
                    }
                }
                listOf(
                    clock(if (first) "00:01" else "00:02"),
                    draft("draft one", Rect(100, 900, 400, 1000), first),
                    draft("draft two", Rect(600, 900, 900, 1000), !first),
                    button("发送", Rect(480, 550, 530, 650), viewId = "target_button"),
                )
            }

            // Found once the clock's digits are left out.
            assertEquals(rejudged, tapOn({ page(true) }, { page(false) }))
        }

    @Test
    fun aPayIsNotTappedOnceTheTotalGainedADigit() =
        runTest {
            val page = { total: String ->
                listOf(
                    text("确认订单"),
                    text("剩余 00:59", Rect(100, 1100, 900, 1170)),
                    text(total, Rect(100, 1300, 900, 1370)),
                    button("确认付款", box, viewId = "pay"),
                )
            }

            // Found once the digits are left out.
            assertEquals(rejudged, tapOn({ page("合计 ¥128.00") }, { page("合计 ¥1280.00") }))
        }

    @Test
    fun aDeleteIsNotTappedOnceTheRecordNumberChanged() =
        runTest {
            val page = { record: String -> listOf(text(record), button("删除", box, viewId = "delete")) }

            // Found once the digits are left out.
            assertEquals(rejudged, tapOn({ page("订单 1001") }, { page("订单 1002") }))
        }

    @Test
    fun twoWindowsTradingTheirButtonsAtThePointWhileTheClockTicksGetNoTouch() =
        runTest {
            // The window over the app's and the app's each hold a button at the point; they trade
            // their labels while a clock ticks in both.
            val page = { top: String, below: String, time: String ->
                Page(listOf(clock(time), button(below, box)), listOf(over(clock(time), button(top, box))))
            }

            assertEquals(moved, tap({ page("OK", "Buy", "00:01") }, { page("Buy", "OK", "00:02") }))
        }
}
