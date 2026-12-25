package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.ref.WeakReference

/**
 * The node fixtures: the action log is shared by a node and its copies, and nothing outside a
 * test keeps the nodes it made. The app's unit tests run in one JVM, so nodes kept for the whole
 * run crowd the tests after them out of the heap.
 */
@RunWith(AndroidJUnit4::class)
class A11yFixturesTest {
    /** A node made by [node] and its log, of which only weak references are left. */
    private fun dropped(): Pair<WeakReference<AccessibilityNodeInfo>, WeakReference<NodeLog>> {
        val made = node("android.widget.Button", Rect(0, 0, 10, 10))
        made.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return WeakReference(made) to WeakReference(made.log)
    }

    @Test
    @Suppress("ExplicitGarbageCollectionCall") // Only a collection shows that nothing else holds the node.
    fun aNodeTheTestNoLongerHoldsIsFreedWithItsLog() {
        val (made, log) = dropped()
        var tries = 0
        while ((made.get() != null || log.get() != null) && tries++ < GC_TRIES) System.gc()
        assertNull("the node", made.get())
        assertNull("its log", log.get())
    }

    @Test
    fun aCopyOfANodeLogsIntoTheNodesLog() {
        val made = node("android.widget.Button", Rect(0, 0, 10, 10))

        @Suppress("DEPRECATION") // The copy Robolectric hands out from getChild and getParent.
        val copy = AccessibilityNodeInfo.obtain(made)

        copy.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        assertSame(made.log, copy.log)
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), made.log.ids)
    }

    @Test
    fun theLogAnswersTheAction() {
        val made = node("android.widget.Button", Rect(0, 0, 10, 10))
        made.log.answer = { action, _ -> action != AccessibilityNodeInfo.ACTION_CLICK }

        assertEquals(
            listOf(false, true),
            listOf(
                made.performAction(AccessibilityNodeInfo.ACTION_CLICK),
                made.performAction(AccessibilityNodeInfo.ACTION_FOCUS),
            ),
        )
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK, AccessibilityNodeInfo.ACTION_FOCUS), made.log.ids)
    }
}

private const val GC_TRIES = 20
