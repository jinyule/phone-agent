package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A node that offers the long-click action without saying it is long-clickable, as the system's
 * file app has each file, takes long clicks: the snapshot says so, and a long press on it is that
 * action, not a touch, which the app may not take (an accessibility gesture's touch has no tool
 * type, and some apps start a selection for a finger only).
 */
@RunWith(AndroidJUnit4::class)
class OfferedLongClickTest {
    private val host = FakeHost()
    private val box = Rect(100, 400, 500, 800)

    /** A file: takes clicks, and offers [actions] beside. */
    private fun file(
        vararg actions: AccessibilityAction,
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ): AccessibilityNodeInfo =
        node("androidx.cardview.widget.CardView", box) {
            viewIdResourceName = "$APP:id/item_root"
            contentDescription = "a.txt"
            isClickable = true
            actions.forEach(::addAction)
            setup()
        }

    /** Presses [file] by ref, [long] or not, on a snapshot of it: the outcome. */
    private suspend fun TestScope.pressed(
        file: AccessibilityNodeInfo,
        long: Boolean = true,
    ): ActionOutcome {
        host.gestures.clear()
        host.show(file)
        val port = mainPort(host)
        val planned = port.snapshot()
        val ref = planned.elements.single { it.resourceId == "item_root" }.ref
        return port.act(UiAction.Tap(Target.Ref(ref), long = long), planned.id, null)
    }

    @Test
    fun aLongPressOnAnElementOfferingTheActionIsThatAction() =
        runTest {
            val file = file(AccessibilityAction.ACTION_LONG_CLICK)

            val outcome = pressed(file)

            assertFalse("the flag stays unset", file.isLongClickable)
            assertEquals(ActionOutcome.Status.Ok, outcome.status)
            assertEquals(listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK), file.log.ids)
            assertTrue("no gesture", host.gestures.isEmpty())
        }

    @Test
    fun aTapOnItIsStillAClick() =
        runTest {
            val file = file(AccessibilityAction.ACTION_LONG_CLICK)

            pressed(file, long = false)

            assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), file.log.ids)
            assertTrue("no gesture", host.gestures.isEmpty())
        }

    @Test
    fun aLongPressOnAnElementOfferingOnlyTheClickIsAGestureHeldInPlace() =
        runTest {
            val file = file(AccessibilityAction.ACTION_CLICK)

            pressed(file)

            assertTrue("no node action", file.log.ids.isEmpty())
            val stroke =
                host.gestures
                    .single()
                    .second
                    .single()
            assertEquals("held in one place", 1, stroke.points.size)
            assertEquals(ScreenTimings().longPressMs, stroke.durationMs)
        }

    @Test
    fun anOfferedLongClickTheAppRefusesIsNotMadeUpForWithATouch() =
        runTest {
            val file = file(AccessibilityAction.ACTION_LONG_CLICK)
            file.log.answer = { _, _ -> false }

            val outcome = pressed(file)

            assertTrue("${outcome.status}", outcome.status is ActionOutcome.Status.Failed)
            assertEquals(listOf(AccessibilityNodeInfo.ACTION_LONG_CLICK), file.log.ids)
            assertTrue("no gesture", host.gestures.isEmpty())
        }

    @Test
    fun aDisabledElementOfferingTheActionIsNotGivenIt() =
        runTest {
            val file = file(AccessibilityAction.ACTION_LONG_CLICK) { isEnabled = false }

            pressed(file)

            assertTrue("no node action", file.log.ids.isEmpty())
        }

    @Test
    fun theOfferedActionCountsLikeTheFlagInEveryFactOfTheNode() {
        val offers =
            node("android.widget.FrameLayout", box) { addAction(AccessibilityAction.ACTION_LONG_CLICK) }
                .with(node("android.widget.TextView", box) { text = "a.txt" })
        val none =
            node("android.widget.FrameLayout", box) { addAction(AccessibilityAction.ACTION_CLICK) }
                .with(node("android.widget.TextView", box) { text = "a.txt" })
        val name = { node: AccessibilityNodeInfo ->
            NodeText.nameOf(node, NodeFacts.roleOf(node), NodeBudget(10)) {}
        }

        assertEquals(setOf(ElementState.LONG_CLICKABLE), NodeFacts.statesOf(offers))
        assertTrue(NodeFacts.interactive(offers))
        assertTrue(NodeFacts.shapeOf(offers, NodeFacts.roleOf(offers)).interactive)
        assertEquals("a.txt", name(offers))
        assertEquals(emptySet<ElementState>(), NodeFacts.statesOf(none))
        assertFalse(NodeFacts.interactive(none))
        assertFalse(NodeFacts.shapeOf(none, NodeFacts.roleOf(none)).interactive)
        assertEquals(null, name(none))
    }

    @Test
    fun anInputTakesLongClicksByItsFlagAlone() {
        val offers = node("android.widget.EditText", box) { addAction(AccessibilityAction.ACTION_LONG_CLICK) }
        offers.isEditable = true

        assertEquals(setOf(ElementState.EDITABLE), NodeFacts.statesOf(offers))
        offers.isLongClickable = true
        assertEquals(setOf(ElementState.EDITABLE, ElementState.LONG_CLICKABLE), NodeFacts.statesOf(offers))
        val readOnly = node("android.widget.EditText", box) { addAction(AccessibilityAction.ACTION_LONG_CLICK) }
        assertEquals("an input by its class", emptySet<ElementState>(), NodeFacts.statesOf(readOnly))
    }

    @Test
    fun nestedViewsAlikeButForTheOfferedActionAreBothKept() =
        runTest {
            val outer = file()
            val inner = file(AccessibilityAction.ACTION_LONG_CLICK) { viewIdResourceName = "$APP:id/inner" }
            host.show(outer.with(inner))

            val shown = mainPort(host).snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF)).elements

            assertEquals(listOf("item_root", "inner"), shown.map { it.resourceId })
            assertEquals(
                listOf(false, true),
                shown.map { ElementState.LONG_CLICKABLE in it.states },
            )
        }

    @Test
    fun anUnnamedElementOfferingTheActionIsShownInBrief() =
        runTest {
            val icon =
                node("android.view.View", Rect(0, 0, 50, 50)) { addAction(AccessibilityAction.ACTION_LONG_CLICK) }
            host.show(icon)

            val shown = mainPort(host).snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF)).elements

            assertEquals(listOf(setOf(ElementState.LONG_CLICKABLE)), shown.map { it.states })
        }
}
