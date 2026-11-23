package dev.phoneagent.app.adapters.screen

import android.content.Context
import android.graphics.Rect
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * A tap by ref on an element no node takes the press for is a touch at the element's center cell
 * of the planned snapshot, aimed as a tap at that cell is ([DisplayGeometry.toPixel]): the touch
 * the policy judges the tap by. The views of a bar that does not take clicks itself, "取消" on the
 * left half and "删除" on the right, have their edge at the bar's pixel center; the center cell's
 * aim is in "取消", and the policy, which allows the tap, judges "取消" there. Which view the down
 * goes to is the view system's own dispatch, of a down at the point sent.
 */
@RunWith(AndroidJUnit4::class)
class RefTouchAimTest {
    private val policy = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val helper = FakeHelperCore()

    @Test
    fun onA1080PxMainDisplayTheTouchGoesDownInTheHalfThePolicyJudged() =
        runTest {
            val size = Size(1080, 2400)
            val host = host(MAIN_DISPLAY, size)
            val halves = mapOf("取消" to Rect(0, 1000, 540, 1100), "删除" to Rect(540, 1000, 1080, 1100))
            host.showOn(MAIN_DISPLAY, size, bar(Rect(0, 1000, 1080, 1100), halves))
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null)
            val planned = port.snapshot(SnapshotOptions())
            val bar = planned.elements.single { it.name == BAR }

            port.act(UiAction.Tap(Target.Ref(bar.ref)), planned.id, judged = null)

            val down =
                host.gestures
                    .single()
                    .second
                    .single()
                    .points
                    .first()
            assertEquals("取消", downOn(halves, size, down))
            assertEquals(PixelPoint(539f, 1047f), down)
            assertEquals(IntentKind.NAVIGATE to null, decide(tapOn(planned, bar.ref.value), planned))
            assertEquals(IntentKind.DELETE to ConfirmReason.DELETE, decide(tapAt(planned, 750, 436), planned))
        }

    @Test
    fun onA720PxBackgroundDisplayTheHelpersPixelIsInTheHalfThePolicyJudged() =
        runTest {
            val size = Size(720, 1600)
            val host = host(HELPER_DISPLAY, size)
            val halves = mapOf("取消" to Rect(0, 700, 181, 760), "删除" to Rect(181, 700, 361, 760))
            host.showOn(HELPER_DISPLAY, size, bar(Rect(0, 700, 361, 760), halves))
            val port = port(host, SurfaceRef(HELPER_DISPLAY, SurfaceKind.AGENT), HelperInput(helper))
            val planned = port.snapshot(SnapshotOptions())
            val bar = planned.elements.single { it.name == BAR }

            port.act(UiAction.Tap(Target.Ref(bar.ref)), planned.id, judged = null)

            val (xs, ys, _) = helper.strokes.single()
            assertEquals("取消", downOn(halves, size, PixelPoint(xs.first().toFloat(), ys.first().toFloat())))
            assertEquals(180 to 728, xs.first() to ys.first())
            assertEquals(IntentKind.NAVIGATE to null, decide(tapOn(planned, bar.ref.value), planned))
            assertEquals(IntentKind.DELETE to ConfirmReason.DELETE, decide(tapAt(planned, 375, 455), planned))
        }

    /**
     * The cost: on an element only one or two cells wide, its center cell's aim may lie in a pixel
     * beside it, in the cell next to it, which the policy judges the tap by too. Here a 2 px wide
     * element on a 1080 px display covers cells 500 and 501; the aim of cell 500 is in "删除"
     * beside it, and the tap asks for the delete.
     */
    @Test
    fun onAnElementTwoCellsWideTheTouchMayGoDownBesideItWhereThePolicyJudgedIt() =
        runTest {
            val size = Size(1080, 2400)
            val host = host(MAIN_DISPLAY, size)
            val row = Rect(0, 1000, 1080, 1100)
            val parts = mapOf("删除" to Rect(0, 1000, 541, 1100), "取消" to Rect(543, 1000, 1080, 1100))
            val thin =
                node("android.view.View", Rect(541, 1000, 543, 1100)) { contentDescription = THIN }
            val root = node("android.widget.LinearLayout", row).with(*buttons(parts), thin)
            host.showOn(MAIN_DISPLAY, size, root)
            val port = port(host, SurfaceRef(MAIN_DISPLAY, SurfaceKind.MAIN), injector = null)
            val planned = port.snapshot(SnapshotOptions())
            val element = planned.elements.single { it.name == THIN }

            port.act(UiAction.Tap(Target.Ref(element.ref)), planned.id, judged = null)

            val down =
                host.gestures
                    .single()
                    .second
                    .single()
                    .points
                    .first()
            assertEquals(500 to 501, element.bounds.left to element.bounds.right)
            assertEquals("删除", downOn(parts + (THIN to Rect(541, 1000, 543, 1100)), size, down))
            assertEquals(PixelPoint(540f, 1047f), down)
            assertEquals(IntentKind.DELETE to ConfirmReason.DELETE, decide(tapOn(planned, element.ref.value), planned))
        }

    /** A host of one display of [size]. */
    private fun host(
        displayId: Int,
        size: Size,
    ) = FakeHost(sizes = mapOf(displayId to size))

    /** A port on [surface] of [host], whose display takes touches as a phone of its size would. */
    private fun TestScope.port(
        host: FakeHost,
        surface: SurfaceRef,
        injector: InputInjector?,
    ): AndroidScreen {
        val touching =
            object : ScreenHost by host {
                override fun touchOf(
                    displayId: Int,
                    size: Size,
                ): TouchSurface = TouchSurface(size.width, size.height, SLOP_PX, LONG_PRESS_MS)
            }
        return AndroidScreen(
            surface = surface,
            connection = { touching },
            system = TestSystem(),
            analyzer = RefDiffAnalyzer(),
            options = AndroidScreen.Options(injector = injector, io = StandardTestDispatcher(testScheduler)),
        )
    }

    /** A bar at [pixels] that takes no clicks, named [BAR], with a button per entry of [halves]. */
    private fun bar(
        pixels: Rect,
        halves: Map<String, Rect>,
    ): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", pixels) { contentDescription = BAR }.with(*buttons(halves))

    private fun buttons(named: Map<String, Rect>): Array<AccessibilityNodeInfo> =
        named.map { (name, rect) -> button(name, rect) }.toTypedArray()

    /** Shows [content] under a full-display root in an application window over all of [displayId], of [size]. */
    private fun FakeHost.showOn(
        displayId: Int,
        size: Size,
        content: AccessibilityNodeInfo,
    ) {
        val pixels = Rect(0, 0, size.width, size.height)
        val root = node("android.widget.FrameLayout", pixels).with(content)
        val window = window(root, id = 1, layer = 1, displayId = displayId)
        shadowOf(window).setBoundsInScreen(pixels)
        windows = mapOf(displayId to listOf(window))
    }

    /**
     * The name of the view of [views], laid out at their pixels on a display of [size], that the
     * view system dispatches a down at [point] to; `null` when none is there.
     */
    private fun downOn(
        views: Map<String, Rect>,
        size: Size,
        point: PixelPoint,
    ): String? {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var took: String? = null
        val display = Placed(context)
        views.forEach { (name, _) ->
            display.addView(
                View(context).apply {
                    setOnTouchListener { _, _ ->
                        took = name
                        true
                    }
                },
            )
        }
        display.layout(0, 0, size.width, size.height)
        views.values.forEachIndexed { index, rect ->
            display.getChildAt(index).layout(rect.left, rect.top, rect.right, rect.bottom)
        }
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, point.x, point.y, 0)
        display.dispatchTouchEvent(down)
        down.recycle()
        return took
    }

    /** A view group that keeps its children where they are laid out. */
    private class Placed(
        context: Context,
    ) : ViewGroup(context) {
        override fun onLayout(
            changed: Boolean,
            l: Int,
            t: Int,
            r: Int,
            b: Int,
        ) = Unit
    }

    private fun tapOn(
        screen: ScreenSnapshot,
        ref: String,
    ) = "phone_tap" to mapOf("screen" to JsonPrimitive(screen.id.value), "ref" to JsonPrimitive(ref))

    private fun tapAt(
        screen: ScreenSnapshot,
        x: Int,
        y: Int,
    ) = "phone_tap" to
        mapOf("screen" to JsonPrimitive(screen.id.value), "x" to JsonPrimitive(x), "y" to JsonPrimitive(y))

    /** The intent and, when it asks, the reason the policy gives [call] on [screen]. */
    private fun decide(
        call: Pair<String, Map<String, JsonPrimitive>>,
        screen: ScreenSnapshot,
    ): Pair<IntentKind, ConfirmReason?> {
        val tool =
            ToolCall(
                id = ToolCallId("c1"),
                taskId = TaskId("t1"),
                sessionId = SessionId("s1"),
                name = call.first,
                args = JsonObject(call.second),
                reason = "a synthetic list",
            )
        val intent = policy.resolver.resolve(tool, RiskClass.WRITE, screen)
        val context = PolicyContext(tool.taskId, SecurityLevel.STANDARD, false, screen, operatedPackages = setOf(APP))
        val verdict = policy.engine.evaluate(tool, intent, context)
        return intent.kind to (verdict as? Verdict.Confirm)?.card?.reason
    }
}

private const val MAIN_DISPLAY = 0

/** The background display the helper injects into. */
private const val HELPER_DISPLAY = 11

private const val BAR = "操作栏"
private const val THIN = "分隔"
private const val SLOP_PX = 24
private const val LONG_PRESS_MS = 400
