package dev.phoneagent.app.adapters.screen

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ElementState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/**
 * Which view takes a touch held on a child of a clickable view, by the platform's own touch
 * dispatch, and what the reader says of the child: `LONG_CLICKABLE` is said only of a view that
 * takes the touch itself. A child that takes no clicks, does not say it is long-clickable and only
 * offers the long-click action takes no touch: the touch is its parent's, and clicks it when let go.
 */
@RunWith(AndroidJUnit4::class)
class OfferedLongClickTouchTest {
    /** What the child is read as, and what a touch held on it came to. */
    private data class Held(
        val states: Set<ElementState>,
        val parentClicks: Int,
        val childLongClicks: Int,
    )

    /** Offers the long-click action on the node of its view, whatever the view says of itself. */
    private object Offering : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(
            host: View,
            info: AccessibilityNodeInfo,
        ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.addAction(AccessibilityAction.ACTION_LONG_CLICK)
        }
    }

    /** Holds a touch for as long as a long press on a child offering the action, which listens for one if [listens]. */
    private fun held(listens: Boolean): Held {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var parentClicks = 0
        var childLongClicks = 0
        val child = View(activity).apply { accessibilityDelegate = Offering }
        if (listens) {
            child.setOnLongClickListener {
                childLongClicks++
                true
            }
        }
        val parent = FrameLayout(activity).apply { setOnClickListener { parentClicks++ } }
        parent.addView(child, FrameLayout.LayoutParams(200, 200))
        activity.setContentView(parent)
        val main = shadowOf(activity.mainLooper)
        main.idle()
        val down = SystemClock.uptimeMillis()
        parent.touch(MotionEvent.ACTION_DOWN, down)
        main.idleFor(Duration.ofMillis(ScreenTimings().longPressMs))
        parent.touch(MotionEvent.ACTION_UP, down)
        main.idle()
        return Held(NodeFacts.statesOf(child.createAccessibilityNodeInfo()), parentClicks, childLongClicks)
    }

    private fun View.touch(
        action: Int,
        down: Long,
    ) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 100f, 100f, 0)
        dispatchTouchEvent(event)
        event.recycle()
    }

    @Test
    fun aChildThatOnlyOffersTheLongClickLeavesTheTouchToItsClickableParent() {
        val seen = listOf(held(listens = false), held(listens = true))

        val offersOnly = Held(emptySet(), parentClicks = 1, childLongClicks = 0)
        val listens = Held(setOf(ElementState.LONG_CLICKABLE), parentClicks = 0, childLongClicks = 1)
        assertEquals(listOf(offersOnly, listens), seen)
    }
}
