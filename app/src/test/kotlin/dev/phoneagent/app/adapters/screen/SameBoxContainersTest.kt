package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.RangeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

private const val FRAME = "android.widget.FrameLayout"
private const val FIELD = "chat-0"
private const val SURFACE = "surface"
private val BOX = Rect(0, 100, 1000, 2000)

/** Below the display. */
private val AWAY = Rect(0, 2000, 1000, 3900)
private val FULL = SnapshotOptions(detail = SnapshotDetail.FULL)

/**
 * Two containers of one box under one parent that nothing tells apart but the nodes themselves, as
 * Chrome has them: one holds the surface the page is drawn on, the other the page. What is below
 * them keeps its refs while the system says that they, and the nodes directly below them, are the
 * same nodes, and gets new ones as soon as one is another node, whatever it holds, or when the
 * containers have a label, react to the user or are out of view.
 */
@RunWith(AndroidJUnit4::class)
class SameBoxContainersTest {
    private val host = FakeHost()

    private fun container(
        bounds: Rect = BOX,
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ) = node(FRAME, bounds, setup = setup)

    /** The container of the surface. */
    private fun surface(
        bounds: Rect = BOX,
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ) = container(bounds, setup).with(node("android.view.SurfaceView", bounds) { viewIdResourceName = SURFACE })

    /** The container of a page titled [title] with a text field and a button. */
    private fun page(
        title: String = "Chat",
        bounds: Rect = BOX,
        setup: AccessibilityNodeInfo.() -> Unit = {},
    ) = container(bounds, setup).with(web(title))

    /** A page titled [title] with a text field and a button. */
    private fun web(title: String = "Chat") =
        node("android.webkit.WebView", Rect(0, 200, 1000, 1900)).with(
            node("android.widget.TextView", Rect(20, 300, 980, 400)) { text = title },
            node("android.widget.EditText", Rect(20, 500, 500, 600)) {
                viewIdResourceName = FIELD
                isEditable = true
                isClickable = true
            },
            button("Send", Rect(600, 500, 800, 600)),
        )

    /** The same node as this one, as a later read has it: what is below it is given anew. */
    @Suppress("DEPRECATION") // The copy Robolectric shadows, as in [node].
    private fun AccessibilityNodeInfo.again(setup: AccessibilityNodeInfo.() -> Unit = {}) =
        AccessibilityNodeInfo.obtain(this).apply(setup)

    /** The window with [containers] in the holder of view id [id]. */
    private fun screen(
        vararg containers: AccessibilityNodeInfo,
        id: String = "holder",
        window: Int = 1,
    ): List<AccessibilityWindowInfo> {
        val holder = node("android.view.ViewGroup", BOX) { viewIdResourceName = "$APP:id/$id" }.with(*containers)
        return listOf(window(node(FRAME, GEOMETRY.pixels).with(holder), id = window))
    }

    private fun show(windows: List<AccessibilityWindowInfo>) {
        host.windows = mapOf(0 to windows)
    }

    private fun ScreenSnapshot.refOf(id: String): String = elements.single { it.resourceId == id }.ref.value

    /** What planning on [before] and acting on [after] gives. */
    private data class Seen(
        val field: Boolean,
        val surface: Boolean,
        val status: ActionOutcome.Status,
        val gestures: Int,
    )

    /**
     * Whether the page's field and the surface keep their refs from [before] to [after], and what a
     * tap by ref on the field, planned on [before], does on [after]. Another screen is read first,
     * so that no ref is the place of its element in a read.
     */
    private fun seen(
        before: List<AccessibilityWindowInfo>,
        after: List<AccessibilityWindowInfo>,
    ): Seen {
        var seen: Seen? = null
        runTest {
            val port = mainPort(host)
            host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
            port.snapshot(FULL)
            show(before)
            val planned = port.snapshot(FULL)
            show(after)
            val field = planned.elements.single { it.resourceId == FIELD }.ref
            val outcome =
                port.act(UiAction.Tap(Target.Ref(field)), planned.id, judged = null, ActionCheck.UNCHECKED)
            val fresh = port.snapshot(FULL)
            seen =
                Seen(
                    field = planned.refOf(FIELD) == fresh.refOf(FIELD),
                    surface = planned.refOf(SURFACE) == fresh.refOf(SURFACE),
                    status = outcome.status,
                    gestures = host.gestures.size,
                )
        }
        return checkNotNull(seen)
    }

    private fun stale(
        reason: StaleReason,
        surface: Boolean = false,
    ) = Seen(field = false, surface = surface, status = ActionOutcome.Status.StaleRef(reason), gestures = 0)

    @Test
    fun whatIsBelowTheSameNodesKeepsItsRefsReadAfterRead() =
        runTest {
            val port = mainPort(host)
            host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
            port.snapshot(FULL)
            show(screen(surface(), page()))

            val reads = List(3) { port.snapshot(FULL).elements.map { e -> e.ref.value } }

            assertEquals(List(3) { reads.first() }, reads)
        }

    @Test
    fun aRefBelowTheSameNodesIsPressed() {
        val shown = screen(surface(), page())

        assertEquals(Seen(field = true, surface = true, ActionOutcome.Status.Ok, gestures = 0), seen(shown, shown))
    }

    @Test
    fun aTapAtAPointBelowTheSameNodesIsMade() =
        runTest {
            val port = mainPort(host)
            show(screen(surface(), page()))
            val planned = port.snapshot()

            val outcome = port.act(UiAction.Tap(Target.Point(700, 275)), planned.id, null, ActionCheck.UNCHECKED)

            assertEquals(ActionOutcome.Status.Ok to 1, outcome.status to host.gestures.size)
        }

    @Test
    fun aTapAtAPointBelowTheSameNodesIsMadeWhenAClockTicked() =
        runTest {
            // The clock gives the whole window new refs; the point is checked with digits left out.
            val port = mainPort(host)
            val surface = surface()
            val page = page()
            val shown = { time: String ->
                val clock = node("android.widget.TextView", Rect(0, 0, 1000, 90)) { text = time }
                val holder = node("android.view.ViewGroup", BOX).with(surface, page)
                listOf(window(node(FRAME, GEOMETRY.pixels).with(clock, holder)))
            }
            show(shown("9:41"))
            val planned = port.snapshot(FULL)
            show(shown("9:42"))

            val asked = ArrayList<TouchMatch>()
            val check =
                object : ActionCheck {
                    override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

                    override suspend fun proceed(
                        read: ScreenSnapshot,
                        match: TouchMatch,
                    ): Boolean = asked.add(match)
                }

            val outcome = port.act(UiAction.Tap(Target.Point(700, 275)), planned.id, null, check)
            val fresh = port.snapshot(FULL)

            assertEquals(ActionOutcome.Status.Ok to 1, outcome.status to host.gestures.size)
            assertEquals(listOf(TouchMatch.DIGITS_ONLY), asked)
            assertEquals("the field keeps its ref", false, planned.refOf(FIELD) == fresh.refOf(FIELD))
        }

    @Test
    fun theRefsFollowTheNodesWhenTheContainersTradePlaces() {
        val surface = surface()
        val page = page()

        val seen = seen(screen(surface, page), screen(page, surface))

        assertEquals(Seen(field = true, surface = true, ActionOutcome.Status.Ok, gestures = 0), seen)
    }

    @Test
    fun anotherNodeHoldingTheSamePageGetsNewRefs() {
        // Another tab showing the same page: its container is another node, the surface's is not.
        val surface = surface()

        val seen = seen(screen(surface, page()), screen(surface, page()))

        assertEquals(stale(StaleReason.AMBIGUOUS, surface = true), seen)
    }

    @Test
    fun anotherPageInTheSameContainerGetsNewRefs() {
        // A link to a page that looks the same, or the same address loaded again: the container
        // stays, the page in it is another node.
        val surface = surface()
        val host = container()

        val seen = seen(screen(surface, host.again().with(web())), screen(surface, host.again().with(web())))

        assertEquals(stale(StaleReason.AMBIGUOUS, surface = true), seen)
    }

    @Test
    fun anotherPageInAContainerInsideTheSameContainerGetsNewRefs() {
        // Two more layers of one box inside the page's container, both the same nodes throughout.
        val surface = surface()
        val host = container()
        val inside = Rect(0, 200, 1000, 1900)
        val layers = List(2) { container(inside) }
        val beside = node("android.view.View", inside)
        val shown = { web: AccessibilityNodeInfo ->
            screen(surface, host.again().with(layers[0].again().with(beside), layers[1].again().with(web)))
        }
        val web = web()

        val same = seen(shown(web), shown(web))
        val another = seen(shown(web()), shown(web()))

        assertEquals(Seen(field = true, surface = true, ActionOutcome.Status.Ok, gestures = 0), same)
        assertEquals(stale(StaleReason.AMBIGUOUS, surface = true), another)
    }

    @Test
    fun theSamePageInTheSameContainerKeepsItsRefsWhenItsContentIsDrawnAnew() {
        val surface = surface()
        val host = container()
        val web = node("android.webkit.WebView", Rect(0, 200, 1000, 1900))
        val shown = {
            val field = node("android.widget.EditText", Rect(20, 500, 500, 600)) { viewIdResourceName = FIELD }
            screen(surface, host.again().with(web.again().with(field)))
        }

        val seen = seen(shown(), shown())

        assertEquals(true to true, seen.field to seen.surface)
    }

    @Test
    fun contentThatIsNotOneNodeInEachReadGetsNewRefs() {
        val surface = surface()
        val host = container()
        val content = node("android.view.View", Rect(0, 200, 1000, 900))
        val like = content.again { className = "android.widget.ListView" }
        val other = node("android.widget.ListView", Rect(0, 200, 1000, 900))
        val second = node("android.view.View", Rect(0, 200, 1000, 900))
        val turned = other.again { className = "android.view.View" }
        val pressed = List(2) { node("android.view.View", Rect(0, 200, 1000, 900)) { isClickable = true } }
        val read = { below: List<AccessibilityNodeInfo> ->
            val windows = screen(surface, host.again().with(*below.toTypedArray()))
            ScreenReader.read(windows, GEOMETRY, OWN).nodes
        }
        // Whether the container and what it holds after are paired.
        val pairs = { before: List<AccessibilityNodeInfo>, after: List<AccessibilityNodeInfo> ->
            val fresh = read(after)
            val paired = RefCarrier.pair(RefCarrier.carry(null, read(before), lastUsed = 0).tree, fresh)
            val container = fresh.indices.single { fresh[it].held?.node == host }
            fresh.indices.filter { it >= container }.map { paired[it] != RefCarrier.NONE }
        }

        assertEquals("the same", listOf(true, true, true), pairs(listOf(content, other), listOf(content, other)))
        assertEquals("twice in both", listOf(true, false, false), pairs(listOf(content, like), listOf(content, like)))
        assertEquals("twice before", listOf(true, false), pairs(listOf(content, like), listOf(content)))
        assertEquals("twice after", listOf(true, false, false), pairs(listOf(content), listOf(content, like)))
        assertEquals("another now", listOf(true, false), pairs(listOf(other), listOf(like)))
        assertEquals(
            "one more like it after",
            listOf(true, false, false),
            pairs(listOf(content), listOf(content, second)),
        )
        assertEquals("one more like it before", listOf(true, false), pairs(listOf(content, second), listOf(content)))
        assertEquals("another turned into it", listOf(true, false), pairs(listOf(content, other), listOf(turned)))
        assertEquals("two alike that react", listOf(true, false, false), pairs(pressed, pressed))
    }

    @Test
    fun bothContainersNewGetNewRefs() {
        val seen = seen(screen(surface(), page()), screen(surface(), page()))

        assertEquals(stale(StaleReason.AMBIGUOUS), seen)
    }

    @Test
    fun containersThatReactToTheUserOrHaveALabelGetNewRefs() {
        val setups =
            mapOf<String, AccessibilityNodeInfo.() -> Unit>(
                "clickable" to { isClickable = true },
                "long clickable" to { isLongClickable = true },
                "scrollable" to { isScrollable = true },
                "checkable" to { isCheckable = true },
                "editable" to { isEditable = true },
                "range" to { rangeInfo = RangeInfo(RangeInfo.RANGE_TYPE_INT, 0f, 9f, 1f) },
                "text" to { text = "Layer" },
                "description" to { contentDescription = "Layer" },
            )

        val seen =
            setups.mapValues { (_, setup) ->
                val shown = screen(surface(setup = setup), page(setup = setup))
                seen(shown, shown)
            }

        assertEquals(setups.mapValues { stale(StaleReason.AMBIGUOUS) }, seen)
    }

    @Test
    fun aContainerAlikeOnOneScreenOnlyGetsANewRef() {
        val page = page()
        val first = surface()
        val second = surface()

        val third = container().with(node("android.view.View", BOX))
        val comes = seen(screen(first, page), screen(first, page, third))
        val alone =
            seen(screen(page, node("android.view.View", BOX) { viewIdResourceName = SURFACE }), screen(second, page))

        assertEquals("the same two, a third beside them", true to true, comes.field to comes.surface)
        assertEquals("the page's alone before", stale(StaleReason.AMBIGUOUS), alone)
    }

    @Test
    fun theSameNodeSeenTwiceIsNotToldApart() {
        val surface = surface()
        val page = page()
        val port = { windows: List<AccessibilityWindowInfo> -> ScreenReader.read(windows, GEOMETRY, OWN).nodes }
        val twice = screen(surface, page, page)

        val planned = RefCarrier.carry(null, port(twice), lastUsed = 0).tree
        val fresh = port(twice)
        val paired = RefCarrier.pair(planned, fresh)

        val containers = fresh.indices.filter { fresh[it].held?.twin == true }
        assertEquals(3, containers.size)
        assertEquals(listOf(containers[0], RefCarrier.NONE, RefCarrier.NONE), containers.map { paired[it] })
    }

    @Test
    fun aNodeSeenTwiceOnOneScreenOnlyIsNotToldApartEither() {
        val surface = surface()
        // Without a label: a second one would change what every node of the window is told by.
        val page = container().with(node("android.view.View", BOX))
        val read = { windows: List<AccessibilityWindowInfo> -> ScreenReader.read(windows, GEOMETRY, OWN).nodes }
        val once = read(screen(surface, page))
        val twice = read(screen(surface, page, page))
        val pairs = { before: List<ReadNode>, after: List<ReadNode> ->
            val paired = RefCarrier.pair(RefCarrier.carry(null, before, lastUsed = 0).tree, after)
            after.indices.filter { after[it].held?.twin == true }.map { paired[it] != RefCarrier.NONE }
        }

        assertEquals("twice after", listOf(true, false, false), pairs(once, twice))
        assertEquals("twice before", listOf(true, false), pairs(twice, once))
    }

    @Test
    fun theSameNodesUnderAChangedWindowGetNewRefs() {
        val surface = surface()
        val page = page()
        val title = { text: String -> node("android.widget.TextView", Rect(0, 0, 1000, 90)) { this.text = text } }
        val shown = { text: String ->
            val holder = node("android.view.ViewGroup", BOX).with(surface, page)
            listOf(window(node(FRAME, GEOMETRY.pixels).with(title(text), holder)))
        }

        assertEquals(stale(StaleReason.WINDOW_CHANGED), seen(shown("example.com/a"), shown("example.com/b")))
    }

    @Test
    fun theSameNodeIdsInAnotherWindowGetNewRefs() {
        // An app started anew may give its views the ids the old ones had; its window has another.
        val surface = surface()
        val page = page()

        val seen = seen(screen(surface, page, window = 1), screen(surface, page, window = 2))

        assertEquals(Triple(false, false, 0), Triple(seen.field, seen.surface, seen.gestures))
        assertStale(seen.status)
    }

    @Test
    fun theSameNodesUnderAnotherParentGetNewRefs() {
        val surface = surface()
        val page = page()

        val seen = seen(screen(surface, page, id = "holder"), screen(surface, page, id = "other"))

        assertEquals(stale(StaleReason.NOT_FOUND), seen)
    }

    @Test
    fun theSameNodesInAnotherBoxGetNewRefs() {
        val surface = surface()
        val page = page()
        val before = screen(surface, page)
        val read = { windows: List<AccessibilityWindowInfo> -> ScreenReader.read(windows, GEOMETRY, OWN).nodes }
        val planned = RefCarrier.carry(null, read(before), lastUsed = 0).tree

        listOf(surface, page).forEach { it.setBoundsInScreen(Rect(0, 100, 1000, 1500)) }
        val fresh = read(screen(surface, page))
        val paired = RefCarrier.pair(planned, fresh)

        assertEquals(
            listOf(RefCarrier.NONE, RefCarrier.NONE),
            fresh.indices.filter { fresh[it].held?.twin == true }.map { paired[it] },
        )
    }

    @Test
    fun aReadHoldsOnlyTheContainersNothingElseTellsApartAndWhatIsDirectlyBelowThem() {
        val drawn = node("android.view.SurfaceView", BOX) { viewIdResourceName = SURFACE }
        val web = web()
        val first = container().with(drawn)
        val second = container().with(web)
        val labelled: AccessibilityNodeInfo.() -> Unit = { text = "Layer" }
        val held = { windows: List<AccessibilityWindowInfo> ->
            ScreenReader.read(windows, GEOMETRY, OWN).nodes.mapNotNull { it.held }
        }

        assertEquals(
            "the two alike",
            listOf(first to true, drawn to false, second to true, web to false),
            held(screen(first, second)).map { it.node to it.twin },
        )
        assertEquals("one alone", emptyList<Any>(), held(screen(second)))
        assertEquals("of two boxes", emptyList<Any>(), held(screen(surface(Rect(0, 100, 1000, 1500)), page())))
        assertEquals("with labels", emptyList<Any>(), held(screen(surface(setup = labelled), page(setup = labelled))))
        assertEquals(
            "the tree of a screen",
            listOf(null, null, first, drawn, second, web, null, null, null),
            tree(screen(first, second)),
        )
    }

    @Test
    fun aReadDoesNotHoldContainersOutOfView() {
        val drawn = node("android.view.SurfaceView", BOX) { viewIdResourceName = SURFACE }
        val web = web()
        val first = container().with(drawn)
        val second = container().with(web)
        // The rest of a long page, below the display: a container without a label for every row.
        val rows =
            List(50) { row ->
                val text = { part: Int -> node("android.widget.TextView", AWAY) { this.text = "Row $row, $part" } }
                container(AWAY).with(text(1), text(2), text(3))
            }
        val holder = node("android.view.ViewGroup", BOX).with(first, second)
        val rest = node("android.view.ViewGroup", BOX) { viewIdResourceName = "$APP:id/rest" }
        val windows =
            listOf(window(node(FRAME, GEOMETRY.pixels).with(holder, rest.with(*rows.toTypedArray()))))

        val nodes = ScreenReader.read(windows, GEOMETRY, OWN).nodes

        assertEquals("the rows and their texts are walked", 200, nodes.count { it.bounds == null })
        assertEquals(
            listOf(first to true, drawn to false, second to true, web to false),
            nodes.mapNotNull { it.held }.map { it.node to it.twin },
        )
    }

    @Test
    fun whatIsBelowContainersOutOfViewGetsNewRefs() {
        // What they hold is drawn past them, on the display, before and after.
        val containers = List(2) { container() }
        val contents = listOf(node("android.view.SurfaceView", BOX) { viewIdResourceName = SURFACE }, web())
        val shown = { bounds: Rect ->
            val moved = containers.map { it.again { setBoundsInScreen(bounds) } }
            screen(*moved.zip(contents) { container, content -> container.with(content) }.toTypedArray())
        }

        val renumbered = stale(StaleReason.AMBIGUOUS)
        assertEquals("they come into view", renumbered, seen(shown(AWAY), shown(BOX)))
        assertEquals("they go out of view", renumbered, seen(shown(BOX), shown(AWAY)))
        assertEquals("they stay out of view", renumbered, seen(shown(AWAY), shown(AWAY)))
    }

    /** The nodes the tree of a snapshot of [windows] holds, node by node. */
    private fun tree(windows: List<AccessibilityWindowInfo>): List<AccessibilityNodeInfo?> =
        RefCarrier
            .carry(null, ScreenReader.read(windows, GEOMETRY, OWN).nodes, lastUsed = 0)
            .tree
            .map { it.held?.node }
}
