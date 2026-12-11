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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/**
 * A held swipe on the main display, where it is an accessibility gesture: the system moves the
 * touch every frame from the down (16 ms at 60 Hz), at the point that far along the line, not at
 * the helper's points, so its first move past an item may come later than the helper's. A move
 * sent more than the margin (100 ms) before the long-press time has arrived by then.
 */
@RunWith(AndroidJUnit4::class)
class MainDisplayGestureTest {
    private val policy = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))
    private val geometry = DisplayGeometry(1080, 2400)
    private val touch = TouchSurface(1080, 2400, 24, 400)

    /** An item that only takes a long press and deletes, 655 px wide. */
    private val item = Rect(0, 960, 655, 1081)

    private val held = UiAction.Swipe(Target.Point(50, 425), Target.Point(900, 425), 430)

    @Test
    fun aHeldSwipeTheSystemMovesPastTheItemTooLateToCountIsALongPressOnTheMainDisplay() {
        val bound = item.right + touch.touchSlopPx
        val (xs, _, times) =
            HelperInput.pointsOf(
                Stroke(listOf(geometry.toPixel(held.from), geometry.toPixel(held.to)), 0, 430),
            )
        val beforeCutoff = times.indices.last { times[it] < 300 }
        val frames = (16L until held.durationMs step 16L).toList()
        val firstPast = frames.first { systemX(it) >= bound }

        assertEquals(297L, times[beforeCutoff])
        assertTrue("the helper's move at 297 ms is past the item", xs[beforeCutoff] >= bound)
        assertFalse("the system's move at 288 ms is on it", systemX(288) >= bound)
        assertEquals(304L, firstPast)
        assertTrue("sent at 304 ms, it may arrive after 400 ms", firstPast + 100 > touch.longPressTimeoutMs)
        assertEquals(ConfirmReason.DELETE, reason(decide(snapshot(SurfaceRef(0, SurfaceKind.MAIN)))))
    }

    @Test
    fun onABackgroundDisplayTheHelpersMovesAreTheOnesSentAndTheSameSwipeIsASwipe() {
        assertEquals(IntentKind.NAVIGATE to Verdict.Allow, decide(snapshot(SurfaceRef(2, SurfaceKind.AGENT))))
    }

    /** Where the system's move [timeMs] after the down is across, rounded to a pixel. */
    private fun systemX(timeMs: Long): Int {
        val from = geometry.toPixel(held.from).x
        val to = geometry.toPixel(held.to).x
        return (from + (to - from) * (timeMs.toFloat() / held.durationMs)).roundToInt()
    }

    private fun reason(decided: Pair<IntentKind, Verdict>): ConfirmReason? =
        (decided.second as? Verdict.Confirm)?.card?.reason

    private fun snapshot(surface: SurfaceRef) =
        ScreenSnapshot(
            id = SnapshotId("s1"),
            surface = surface,
            pkg = "com.example.synthetic",
            activity = null,
            elements =
                listOf(
                    UiElement(
                        ref = ElementRef("e1"),
                        role = ElementRole.BUTTON,
                        name = "删除",
                        value = null,
                        hint = null,
                        bounds = requireNotNull(geometry.normalize(item)),
                        states = setOf(ElementState.LONG_CLICKABLE),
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

    private fun decide(screen: ScreenSnapshot): Pair<IntentKind, Verdict> {
        val call =
            ToolCall(
                id = ToolCallId("c1"),
                taskId = TaskId("t1"),
                sessionId = SessionId("s1"),
                name = "phone_swipe",
                args =
                    JsonObject(
                        mapOf(
                            "x1" to JsonPrimitive(held.from.x),
                            "y1" to JsonPrimitive(held.from.y),
                            "x2" to JsonPrimitive(held.to.x),
                            "y2" to JsonPrimitive(held.to.y),
                            "durationMs" to JsonPrimitive(held.durationMs),
                        ),
                    ),
                reason = "a synthetic list",
            )
        val intent = policy.resolver.resolve(call, RiskClass.WRITE, screen)
        val context =
            PolicyContext(
                call.taskId,
                SecurityLevel.STANDARD,
                false,
                screen,
                operatedPackages = setOf("com.example.synthetic"),
            )
        return intent.kind to policy.engine.evaluate(call, intent, context)
    }
}
