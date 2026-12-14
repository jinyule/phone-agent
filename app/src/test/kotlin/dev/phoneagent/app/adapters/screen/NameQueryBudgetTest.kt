package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ElementRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityNodeInfo

/**
 * Counts each child query ([ChildQueryShadow.queries]), whatever it answers; answers `null` for a
 * child whose view id is [UNREADABLE], as for a child the app could not hand over.
 */
@Implements(AccessibilityNodeInfo::class)
class ChildQueryShadow : ShadowAccessibilityNodeInfo() {
    @Implementation
    override fun getChild(index: Int): AccessibilityNodeInfo? {
        queries++
        return super.getChild(index)?.takeUnless { it.viewIdResourceName == UNREADABLE }
    }

    companion object {
        /** Child queries made since it was last set. */
        var queries = 0
    }
}

/**
 * The child queries that name a clickable container without a label of its own (the text of its
 * descendants) come out of the read's node budget ([ScreenReader.MAX_NODES]), as the walk's own
 * do: a read makes no more child queries than the budget, however many such containers it names.
 * A container the budget ran out in while naming it has no name, not the part of it found, and
 * its window is read in part and not walked, as one the budget ran out in; a read within the
 * budget names each container by all its descendants' text.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [ChildQueryShadow::class])
class NameQueryBudgetTest {
    private val row = Rect(0, 0, 1000, 100)

    private fun text(said: String): AccessibilityNodeInfo = node("android.widget.TextView", row) { text = said }

    private fun container(vararg children: AccessibilityNodeInfo): AccessibilityNodeInfo =
        node("android.widget.LinearLayout", row) { isClickable = true }.with(*children)

    /** A clickable container without a label, its text [said] at the end of a chain of five plain views. */
    private fun deep(said: String): AccessibilityNodeInfo =
        container(
            (1..5).fold(text(said)) { below, _ -> node("android.widget.FrameLayout", row).with(below) },
        )

    /**
     * [count] times one text, each a child query of its own: one node, as every node made here is
     * kept by the fixtures for the rest of the test JVM.
     */
    private fun fillers(count: Int): Array<AccessibilityNodeInfo> = text("Item").let { one -> Array(count) { one } }

    /** [nodes] under the root of window 1, read with the child queries counted. */
    private fun read(vararg nodes: AccessibilityNodeInfo): TreeRead {
        val windows = listOf(window(node("android.widget.FrameLayout", GEOMETRY.pixels).with(*nodes)))
        ChildQueryShadow.queries = 0
        return ScreenReader.read(windows, GEOMETRY, OWN)
    }

    private fun TreeRead.names(): List<String?> =
        elements.filter { it.element.role == ElementRole.BUTTON }.map { it.element.name }

    /** Whether the read walked window 1's tree ([TouchWindow.tree]) and got all of it. */
    private fun TreeRead.whole(): Pair<Boolean, Boolean> = touchWindows.single { it.id == 1 }.tree to (1 !in partial)

    @Test
    fun aReadNamingManyContainersMakesNoMoreChildQueriesThanTheBudget() {
        // Each container takes seven queries to walk and six more to name: the walk alone would
        // fit in the budget, the names with it would not.
        val count = 500
        val read = read(*Array(count) { deep("Row $it") })

        assertTrue("queries ${ChildQueryShadow.queries}", ChildQueryShadow.queries <= ScreenReader.MAX_NODES)
        // The containers named before the budget ran out are named in full, in order.
        val named = read.names().takeWhile { it != null }
        assertEquals(List(named.size) { "Row $it" }, named)
        assertTrue("named ${named.size}", named.size in 1 until count)
        assertEquals(false to false, read.whole())
    }

    @Test
    fun aContainerTheBudgetRanOutInWhileNamingItHasNoNameAndItsWindowIsNotWalked() {
        // The root and the texts before it leave the container its own query and one of its
        // children's: "A" is queried, "B" is not.
        val filler = fillers(ScreenReader.MAX_NODES - 3)
        val read = read(*filler, container(text("A"), text("B"), text("C")))

        assertEquals(listOf(null), read.names())
        assertEquals(false to false, read.whole())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    @Test
    fun aContainerTheBudgetRanOutInBelowItsFirstLevelHasNoNameToo() {
        // The container's two children are queried, "A" and a view holding "B"; "B" is not.
        val filler = fillers(ScreenReader.MAX_NODES - 4)
        val read = read(*filler, container(text("A"), node("android.widget.FrameLayout", row).with(text("B"))))

        assertEquals(listOf(null), read.names())
        assertEquals(false to false, read.whole())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    /**
     * A clickable container without a label at [box], which shows nothing on the display, holding
     * two texts, then a text on the display: the read keeps no element of the container and
     * queries nothing to name it, so the budget is enough for the text after it.
     */
    private fun readPastAContainerNotShownAt(box: Rect): TreeRead {
        val container =
            node("android.widget.LinearLayout", box) { isClickable = true }.with(
                node("android.widget.TextView", box) { text = "A" },
                node("android.widget.TextView", box) { text = "B" },
            )
        // The root, the fillers, the container, its two children and the text are a query each.
        return read(*fillers(ScreenReader.MAX_NODES - 5), container, text("Shown"))
    }

    private fun TreeRead.shows(name: String): Boolean = elements.any { it.element.name == name }

    @Test
    fun aContainerOffTheDisplayTakesNoQueryToNameIt() {
        val read = readPastAContainerNotShownAt(Rect(-500, -500, -10, -10))

        assertTrue("shown ${read.elements.map { it.element.name }}", read.shows("Shown"))
        assertEquals(true to true, read.whole())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    @Test
    fun aContainerTooSmallToTouchTakesNoQueryToNameIt() {
        val read = readPastAContainerNotShownAt(Rect(10, 10, 11, 11))

        assertTrue("shown ${read.elements.map { it.element.name }}", read.shows("Shown"))
        assertEquals(true to true, read.whole())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    private fun unreadable(): AccessibilityNodeInfo =
        node("android.widget.TextView", row) {
            text = "Lost"
            viewIdResourceName = UNREADABLE
        }

    @Test
    fun aChildThatCannotBeReadTakesAQueryOfTheBudget() {
        // The root, the fillers and the child that cannot be read spend the budget: "Shown" is not queried.
        val read = read(*fillers(ScreenReader.MAX_NODES - 2), unreadable(), text("Shown"))

        assertEquals(false, read.shows("Shown"))
        assertEquals(false to false, read.whole())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    @Test
    fun aChildThatCannotBeReadTakesAQueryOfTheBudgetInAName() {
        // The root, the fillers and the container leave its name one query, which its first child,
        // that cannot be read, takes: "A" is not queried.
        val read = read(*fillers(ScreenReader.MAX_NODES - 3), container(unreadable(), text("A")))

        assertEquals(listOf(null), read.names())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    @Test
    fun aContainerTheBudgetRanOutAtBeforeAnyOfItsTextHasNoName() {
        // The root, the fillers and the container spend the budget: none of its children is queried.
        val read = read(*fillers(ScreenReader.MAX_NODES - 2), container(text("A"), text("B")))

        assertEquals(listOf(null), read.names())
        assertEquals(false to false, read.whole())
        assertEquals(ScreenReader.MAX_NODES - 1, ChildQueryShadow.queries)
    }

    @Test
    fun aContainerTheBudgetRanOutInAfterTextLongerThanANameHasNoName() {
        // As in the cut above, "B" is not queried; what was found is longer than a name it would
        // otherwise be cut to.
        val long = "L".repeat(NodeText.MAX_AGGREGATE + 10)
        val read = read(*fillers(ScreenReader.MAX_NODES - 3), container(text(long), text("B")))

        assertEquals(listOf(null), read.names())
        assertEquals(false to false, read.whole())
    }

    @Test
    fun aReadWithinTheBudgetNamesAContainerByAllItsDescendantsText() {
        val filler = fillers(ScreenReader.MAX_NODES - 10)
        val read = read(*filler, container(text("A"), text("B"), text("C")))

        assertEquals(listOf("A B C"), read.names())
        assertEquals(true to true, read.whole())
        // The walk's queries, then the three that name the container.
        assertEquals(ScreenReader.MAX_NODES - 10 + 1 + 3 + 3, ChildQueryShadow.queries)
    }
}
