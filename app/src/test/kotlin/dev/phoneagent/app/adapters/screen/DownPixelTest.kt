package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A touch goes down on the pixel the production mapping gives ([DisplayGeometry.toPixel]), one
 * whole pixel of its cell when the cell holds one, else the pixel under its middle: on a
 * background display the helper's ([HelperInput.pointsOf]), on the main display the gesture's.
 * On an axis of fewer pixels than cells, a cell may hold no pixel and give the one of the cell
 * before it, so a point just past a control's bounds on the grid can go down on it. Taps and
 * swipes from such a point are judged as touches of that control, and so is a touch next to a
 * control in the pixel past it when the cell's center lies in the control's last pixel.
 */
@RunWith(AndroidJUnit4::class)
class DownPixelTest {
    private val policy = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))

    @Test
    fun onA720PxWideBackgroundDisplayCells48And49GoDownOnTheSamePixelOfTheSendButton() {
        // Cell 49 holds no pixel (35.28 to 36.0 px); its middle, 35.64 px, is in pixel 35, cell 48.
        val geometry = DisplayGeometry(720, 1600)
        val send = Rect(10, 700, 36, 760)
        val screen = screen(geometry, send, SurfaceRef(2, SurfaceKind.AGENT), TouchSurface(720, 1600, 16, 400))

        assertEquals(
            48,
            screen.elements
                .single()
                .bounds.right,
        )
        assertEquals(listOf(35, 35), listOf(48, 49).map { helperDown(geometry, Target.Point(it, 450)).first })
        assertTrue(send.contains(35, helperDown(geometry, Target.Point(49, 450)).second))
        assertEquals(
            listOf(OUTWARD, OUTWARD, OUTWARD, OUTWARD),
            listOf(tap(48, 450), tap(49, 450), swipe(48, 450, 20, 450), swipe(49, 450, 20, 450)).map {
                decide(it, screen)
            },
        )
    }

    @Test
    fun onA320PxWideBackgroundDisplayCells138And139GoDownOnTheLastPixelOfTheSendButton() {
        // Cells 138 and 139 hold no pixel; their middles, 44.32 and 44.64 px, are in pixel 44, cell 137.
        val geometry = DisplayGeometry(320, 711)
        val send = Rect(10, 280, 45, 330)
        val screen = screen(geometry, send, SurfaceRef(2, SurfaceKind.AGENT), TouchSurface(320, 711, 8, 400))

        assertEquals(
            137,
            screen.elements
                .single()
                .bounds.right,
        )
        assertEquals(listOf(44, 44), listOf(138, 139).map { helperDown(geometry, Target.Point(it, 425)).first })
        assertEquals(
            listOf(OUTWARD, OUTWARD, OUTWARD, OUTWARD),
            listOf(tap(138, 425), tap(139, 425), swipe(138, 425, 50, 425), swipe(139, 425, 50, 425)).map {
                decide(it, screen)
            },
        )
    }

    @Test
    fun onA1080PxWideMainDisplayAGestureAtCell401NextToTheSendButtonThatEndsAt400IsJudgedAsATouchOfIt() {
        // Cell 401's middle, 433.62 px, is in the button's last pixel, 433; the gesture goes down
        // on 434, the one pixel the cell holds, past the button.
        val geometry = DisplayGeometry(1080, 2400)
        val send = Rect(300, 1000, 434, 1080)
        val screen = screen(geometry, send, SurfaceRef(0, SurfaceKind.MAIN), TouchSurface(1080, 2400, 24, 400))
        val down = geometry.toPixel(Target.Point(401, 430))

        assertEquals(
            400,
            screen.elements
                .single()
                .bounds.right,
        )
        assertEquals(434f, down.x)
        assertTrue(down.y >= send.top && down.y < send.bottom)
        assertEquals(
            listOf(OUTWARD, OUTWARD, OUTWARD, OUTWARD),
            listOf(tap(400, 430), tap(401, 430), swipe(400, 430, 330, 430), swipe(401, 430, 330, 430)).map {
                decide(it, screen)
            },
        )
    }

    /** Where the helper puts the down of a touch at [point], in pixels. */
    private fun helperDown(
        geometry: DisplayGeometry,
        point: Target.Point,
    ): Pair<Int, Int> {
        val (xs, ys, _) = HelperInput.pointsOf(Stroke(listOf(geometry.toPixel(point)), 0, 1))
        return xs.first() to ys.first()
    }

    private fun tap(
        x: Int,
        y: Int,
    ): Pair<String, Map<String, JsonElement>> =
        "phone_tap" to mapOf("screen" to JsonPrimitive("s1"), "x" to JsonPrimitive(x), "y" to JsonPrimitive(y))

    private fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
    ): Pair<String, Map<String, JsonElement>> =
        "phone_swipe" to
            mapOf(
                "x1" to JsonPrimitive(x1),
                "y1" to JsonPrimitive(y1),
                "x2" to JsonPrimitive(x2),
                "y2" to JsonPrimitive(y2),
                "durationMs" to JsonPrimitive(300),
            )

    /** A screen with one send button at [rect] in pixels. */
    private fun screen(
        geometry: DisplayGeometry,
        rect: Rect,
        surface: SurfaceRef,
        touch: TouchSurface,
    ) = ScreenSnapshot(
        id = SnapshotId("s1"),
        surface = surface,
        pkg = APP,
        activity = null,
        elements =
            listOf(
                UiElement(
                    ref = ElementRef("e1"),
                    role = ElementRole.BUTTON,
                    name = "发送",
                    value = null,
                    hint = null,
                    bounds = requireNotNull(geometry.normalize(rect)),
                    states = setOf(ElementState.CLICKABLE),
                    secret = false,
                    parent = null,
                    window = null,
                    resourceId = null,
                ),
            ),
        ocr = null,
        quality = TreeQuality.GOOD,
        flags = emptySet(),
        fingerprint = "synthetic",
        touch = touch,
    )

    /** The intent and, when it asks, the reason the policy gives [call] on [screen]. */
    private fun decide(
        call: Pair<String, Map<String, JsonElement>>,
        screen: ScreenSnapshot,
    ): Pair<IntentKind, ConfirmReason?> {
        val tool =
            ToolCall(
                id = ToolCallId("c1"),
                taskId = TaskId("t1"),
                sessionId = SessionId("s1"),
                name = call.first,
                args = JsonObject(call.second),
                reason = "a synthetic chat",
            )
        val intent = policy.resolver.resolve(tool, RiskClass.WRITE, screen)
        val context = PolicyContext(tool.taskId, SecurityLevel.STANDARD, false, screen, operatedPackages = setOf(APP))
        val verdict = policy.engine.evaluate(tool, intent, context)
        return intent.kind to (verdict as? Verdict.Confirm)?.card?.reason
    }
}

private val OUTWARD = IntentKind.OUTWARD to ConfirmReason.OUTWARD
