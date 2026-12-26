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
 * file app has each file, takes long clicks when it takes clicks: the snapshot says so, and a long
 * press on it is that action, not a touch, which the app may not take (an accessibility gesture's
 * touch has no tool type, and some apps start a selection for a finger only). One that takes no
 * clicks takes no touch either, and offering the action says nothing of it.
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
    fun onANodeThatTakesNoClicksTheOfferedActionCountsInNoFactOfTheNode() {
        val container = { flagged: Boolean ->
            node("android.widget.FrameLayout", box) {
                addAction(AccessibilityAction.ACTION_LONG_CLICK)
                isLongClickable = flagged
                isFocusable = true
            }.with(node("android.widget.TextView", box) { text = "a.txt" })
        }
        val offers = container(false)
        val flagged = container(true)
        val name = { node: AccessibilityNodeInfo ->
            NodeText.nameOf(node, NodeFacts.roleOf(node), NodeBudget(10)) {}
        }

        assertEquals(emptySet<ElementState>(), NodeFacts.statesOf(offers))
        assertFalse(NodeFacts.interactive(offers))
        assertFalse(NodeFacts.shapeOf(offers, NodeFacts.roleOf(offers)).interactive)
        assertEquals(null, name(offers))
        assertEquals(setOf(ElementState.LONG_CLICKABLE), NodeFacts.statesOf(flagged))
        assertTrue(NodeFacts.interactive(flagged))
        assertTrue(NodeFacts.shapeOf(flagged, NodeFacts.roleOf(flagged)).interactive)
        assertEquals("a.txt", name(flagged))
    }

    @Test
    fun anInputTakesLongClicksByItsFlagAlone() {
        val states = { cls: String, editable: Boolean, flagged: Boolean ->
            val input =
                node(cls, box) {
                    addAction(AccessibilityAction.ACTION_LONG_CLICK)
                    isClickable = true
                    isEditable = editable
                    isLongClickable = flagged
                }
            NodeFacts.statesOf(input)
        }
        val editable = setOf(ElementState.CLICKABLE, ElementState.EDITABLE)

        assertEquals(editable, states("android.widget.EditText", true, false))
        assertEquals(editable + ElementState.LONG_CLICKABLE, states("android.widget.EditText", true, true))
        assertEquals("by being editable", editable, states("android.view.View", true, false))
        assertEquals("by its class", setOf(ElementState.CLICKABLE), states("android.widget.EditText", false, false))
    }

    @Test
    fun anOfferedActionNeitherSeparatesDuplicateViewsNorPassesToTheOneKept() =
        runTest {
            val outer = file()
            val inner = file(AccessibilityAction.ACTION_LONG_CLICK) { viewIdResourceName = "$APP:id/inner" }
            host.show(outer.with(inner))

            val shown = mainPort(host).snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF)).elements

            assertEquals(listOf("item_root"), shown.map { it.resourceId })
            assertEquals(setOf(ElementState.CLICKABLE), shown.single().states)
        }

    @Test
    fun theFlagStillSeparatesSiblingsEvenWhenBothTakeLongClicks() =
        runTest {
            val icon = file { isLongClickable = true }
            val pay = file(AccessibilityAction.ACTION_LONG_CLICK) { viewIdResourceName = "$APP:id/btn_pay" }
            val label = node("android.widget.TextView", box) { text = "立即支付" }
            host.show(icon, pay.with(label))

            val shown = mainPort(host).snapshot().elements

            assertEquals(listOf("item_root", "btn_pay", null), shown.map { it.resourceId })
            assertTrue(shown.take(2).all { ElementState.LONG_CLICKABLE in it.states })
            assertEquals(shown[1].ref, shown.last().parent)
        }

    @Test
    fun anUnnamedElementThatTakesNoClicksIsNotShownInBriefForOfferingTheAction() =
        runTest {
            val icon = { left: Int, flagged: Boolean ->
                node("android.view.View", Rect(left, 0, left + 50, 50)) {
                    addAction(AccessibilityAction.ACTION_LONG_CLICK)
                    isLongClickable = flagged
                }
            }
            host.show(icon(0, false), icon(500, true))

            val shown = mainPort(host).snapshot(SnapshotOptions(detail = SnapshotDetail.BRIEF)).elements

            assertEquals(listOf(500 to setOf(ElementState.LONG_CLICKABLE)), shown.map { it.bounds.left to it.states })
        }
}
