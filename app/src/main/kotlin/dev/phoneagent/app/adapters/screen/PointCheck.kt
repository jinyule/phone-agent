package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiElement

/**
 * A screen an action was planned or judged on, as a touch is checked against a fresh read: its
 * [elements] (refs and parents as the snapshot shows them), the windows a touch could land on,
 * top-most first ([windows]), for each element of the fresh read, the ref of its element that one
 * is ([carried], the pairing [RefCarrier.pair] gives), or `null` for none, and the [detail] the
 * screen was read at. [loose] is the same with windows told without digits (`pair` with
 * `withoutDigits`), worked out when first asked for by [looseOf]; [carried] when not given.
 */
internal class Seen(
    val elements: List<UiElement>,
    val windows: List<TouchWindow>,
    val carried: List<ElementRef?>,
    val detail: SnapshotDetail,
    looseOf: () -> List<ElementRef?> = { carried },
) {
    /** For each element of the fresh read, its element here, windows told without digits. */
    val loose: List<ElementRef?> by lazy(LazyThreadSafetyMode.NONE, looseOf)

    /** How to make one. */
    companion object {
        /** [observed] with [carried], the pairing of the fresh read with it, and [looseOf] that without digits. */
        fun of(
            observed: Observed,
            carried: List<ElementRef?>,
            looseOf: () -> List<ElementRef?> = { carried },
        ): Seen = Seen(observed.snapshot.elements, observed.windows, carried, observed.detail, looseOf)
    }
}

/**
 * What [PointCheck.found] found of a touch: why it must not be made ([stale], `null` when it may),
 * and how what it reaches was found ([match]): [TouchMatch.DIGITS_ONLY] only when it is made only
 * with windows told without digits.
 */
internal class PointFinding(
    val stale: StaleReason?,
    val match: TouchMatch,
)

/**
 * A touch about to be made, aimed at [point] (0–999) of a fresh read and made at [pixel], the one
 * whole pixel [DisplayGeometry.toPixel] gives that point; [long] for a long press. A tap's point is
 * its own, a swipe that presses is checked at its start; a gesture pressed by ref is aimed at the
 * center of the element, whose bounds are the same on the fresh read as on every screen the ref
 * was found on ([RefMatcher]), so the point is the same on each.
 */
internal class Touch(
    val point: Target.Point,
    val pixel: PixelPoint,
    val long: Boolean,
)

/**
 * Whether a touch would reach now what the screens it was planned and judged on show at its point
 * (phase1 §3.3 "和 PolicyEngine 对齐"). A touch that may reach one of this app's own windows is
 * not judged here: it is refused as one on this app's screens ([Aims.ownAt]), before anything
 * else. A touch that would land on the soft keyboard is never made (KEYBOARD), whatever those
 * screens showed: the policy judges what lies under the keyboard, never its keys. Nor is one that
 * may reach a window the policy never saw into (COVERED), on the fresh read or on any of those
 * screens: among the windows the touch may go to ([TouchWindows.at]), one whose tree the read did
 * not walk ([TouchWindow.tree]: an accessibility overlay, the magnifier, the split-screen
 * divider, a status or navigation bar, a window whose root cannot be read, one the node budget
 * ran out in or before; on the fresh read, the keyboard and this app's windows are told apart
 * first, as above). Else these are compared with
 * each screen (MOVED when one differs):
 * - the innermost elements at the touch that take it: the elements containing it that take a
 *   click (a long press: a click or a long click) and are not disabled, with no other such element
 *   below them. On each screen they are found at [Touch.point] as the policy finds them there (its
 *   `Tree.under`, edges of the 0–999 bounds included); on the fresh read, at [Touch.pixel] in
 *   display pixels, where the touch is made. Those of the fresh read are told for the screen's by
 *   its [Seen.carried]: one it pairs with nothing differs from any, however alike, as the policy
 *   reads the page around the point too, and a text changing elsewhere in the window (a checkout's
 *   title, a clock) gives every element of the window outside lists a new ref; nor does an element
 *   whose identity is not [ElementIdentity.reliable], on either side, pair with any. A pixel on
 *   the edge of an element whose 0–999 bounds hold the point, but whose pixels do not hold the
 *   pixel, differs too: the touch would not reach what the policy judged there. Every element that
 *   takes a touch is shown at every [SnapshotDetail], so the detail a screen was read at changes
 *   nothing here;
 * - with none on either, what the policy judges in their stead (`Tree.under`'s fallback): the
 *   smallest element there, among those the screen's [Seen.detail] shows (the first in reading
 *   order of equal ones), told by the pairing as well (one it pairs with nothing differs), with its
 *   name and value and the names inside it as the policy reads them (`Elements.content`). A view
 *   taking touches without saying so (a touch listener, a Compose pointer input, a WebView) is
 *   judged as that element: "Cancel" become "Pay now" there would be touched otherwise;
 * - the window the touch goes to, by id ([TouchWindows.hit]): the top-most one taking touches at
 *   [Touch.pixel] among every window a touch may land on ([TreeRead.touchWindows]). A window that
 *   came up over the place since, even one that takes nothing there, gets the touch. When which
 *   window it goes to is not known, on the fresh read or on a screen (no window takes touches
 *   there, or one above lies nobody knows where), it is not the same: neither read tells what the
 *   touch reaches.
 *
 * Last, what the policy judged there must come from the window the touch goes to: at least one of
 * the elements that take the touch there, else, with none, the element judged in their stead, as
 * each screen's detail shows it, when it shows one there. Else the touch would reach a window
 * that holds nothing the policy judged there, only windows below it do (COVERED). Not all of
 * them need to: over an app's screen, a dialog's button and the screen's button below it at the
 * same point are both judged, the strictest verdict holding. A point where no screen, nor the
 * fresh read at that screen's detail, shows any element is empty, and the touch there is made:
 * the policy judged an empty point, on a window the read walked missing no node. A touch that may
 * go to a window the read did not walk is refused before (COVERED); so is one, once the checks
 * above hold, going to a window the read got only in part ([TreeRead.partial]: a node deeper than
 * [ScreenReader.MAX_DEPTH], one the node budget left, or a child that could not be read), whatever
 * the read got at its point: the node the read missed may take a touch anywhere in its window, as
 * neither its bounds nor its parent's bound where (a virtual tree, a TouchDelegate). A press by
 * ref the element of which takes the press (the click, or the long click of a long press) is made
 * through accessibility, not checked here, and is made there as anywhere; one no element takes is
 * a touch at the element's center, checked as any.
 */
internal object PointCheck {
    /**
     * Why [touch] would not reach on [read] what each of [screens] shows at its point: KEYBOARD,
     * COVERED, MOVED; `null` when it would, or when it may reach a window of [ownPackage], this
     * app, which is refused before ([Aims.ownAt]). Only by the pairing ([Seen.carried]).
     */
    fun check(
        screens: List<Seen>,
        read: TreeRead,
        touch: Touch,
        ownPackage: String,
    ): StaleReason? =
        found(screens, read, touch, ownPackage).let {
            if (it.match ==
                TouchMatch.EXACT
            ) {
                it.stale
            } else {
                StaleReason.MOVED
            }
        }

    /**
     * As [check], but a touch [check] finds MOVED that would not be stale at all with windows told
     * without digits ([Seen.loose] in place of [Seen.carried]) is not stale here: its
     * [PointFinding.match] is [TouchMatch.DIGITS_ONLY], and the screen port asks the policy about
     * it with that match. Every other finding is [check]'s, [TouchMatch.EXACT].
     */
    fun found(
        screens: List<Seen>,
        read: TreeRead,
        touch: Touch,
        ownPackage: String,
    ): PointFinding {
        val at = Landing(read, touch, ownPackage)
        val strict = at.stale(screens, at.holds(screens, Seen::carried))
        val loose = strict == StaleReason.MOVED && at.stale(screens, at.holds(screens, Seen::loose)) == null
        return if (loose) PointFinding(null, TouchMatch.DIGITS_ONLY) else PointFinding(strict, TouchMatch.EXACT)
    }

    /** A touch about to be made on [read]: where it lands ([window], the elements that take it there, [now]). */
    private class Landing(
        private val read: TreeRead,
        private val touch: Touch,
        private val ownPackage: String,
    ) {
        val window = TouchWindows.hit(read.touchWindows, touch.pixel)
        val now: List<Int> =
            innermost(read.elements.map { it.element }, touch.long) {
                read.elements[it].pixels.contains(touch.pixel.x.toInt(), touch.pixel.y.toInt())
            }

        /**
         * Whether it reaches what each of [screens] shows at its point, the elements of [read] told
         * for a screen's by [carriedOf] (the pairing, or that without digits), and in the same window.
         */
        fun holds(
            screens: List<Seen>,
            carriedOf: (Seen) -> List<ElementRef?>,
        ): Boolean =
            screens.all { screen ->
                val carried = carriedOf(screen)
                val then = innermost(screen.elements, touch.long) { screen.elements[it].bounds.holds(touch.point) }
                val same = then.map { screen.elements[it].ref }.toSet() == now.map { carried[it] }.toSet()
                val sameWindow = window != null && TouchWindows.hit(screen.windows, touch.pixel)?.id == window.id
                same && sameWindow && (then.isNotEmpty() || sameFallback(screen, carried, read, touch))
            }

        /** Why it must not be made, [holds] saying whether it reaches what [screens] show; `null` when it may. */
        fun stale(
            screens: List<Seen>,
            holds: Boolean,
        ): StaleReason? {
            val windows = listOf(read.touchWindows) + screens.map(Seen::windows)
            return when {
                Aims.ownAt(read, touch.pixel, ownPackage) -> null
                window?.keyboard == true -> StaleReason.KEYBOARD
                windows.any { covered(it) } -> StaleReason.COVERED
                !holds -> StaleReason.MOVED
                window != null && window.id in read.partial -> StaleReason.COVERED
                !fromWindow(screens) -> StaleReason.COVERED
                else -> null
            }
        }

        /**
         * What the policy judged there, on the fresh read, comes from the window the touch goes to:
         * one of the elements taking the touch, else, on each of [screens], the one judged in their
         * stead, when there is one.
         */
        private fun fromWindow(screens: List<Seen>): Boolean {
            val inWindow = { i: Int -> read.elements[i].place.windowId == window?.id }
            return if (now.isNotEmpty()) {
                now.any(inWindow)
            } else {
                screens.all { fallbackOn(read, it.detail, touch)?.let(inWindow) != false }
            }
        }

        /** Whether it may go to a window of [windows] whose tree the read did not walk. */
        private fun covered(windows: List<TouchWindow>): Boolean =
            TouchWindows.at(windows, touch.pixel).any { !it.tree }
    }

    /**
     * Why a touch at [pixel] must not be made now, looked at just before it is made: the window it
     * would go to among [windows], the display's windows now, is the soft keyboard (KEYBOARD), or
     * is not the one it goes to on [read] (MOVED), or is, but its root can no longer be read
     * (COVERED); `null` when it is the same. Only the windows are looked at, and the root of that
     * one, not what they hold, so the look is quick; what changed inside the same window since
     * [read] is not seen. A window the read had no tree of was refused by [check] already.
     */
    fun lastLook(
        read: TreeRead,
        windows: List<AccessibilityWindowInfo>,
        pixel: PixelPoint,
    ): StaleReason? {
        // No tree is walked here.
        val now = TouchWindows.hit(ScreenReader.touchWindows(windows, packageOf = { null }, walked = { false }), pixel)
        return when {
            now?.keyboard == true -> StaleReason.KEYBOARD
            now == null || now.id != TouchWindows.hit(read.touchWindows, pixel)?.id -> StaleReason.MOVED
            windows.first { it.id == now.id }.root == null -> StaleReason.COVERED
            else -> null
        }
    }

    /**
     * The touch [Actuator.tap] makes at the center of [element] when no element takes the press,
     * on a display of [geometry]; [long] for a long press.
     */
    fun center(
        element: ReadElement,
        long: Boolean,
        geometry: DisplayGeometry,
    ): Touch {
        val point = element.element.bounds.center()
        return Touch(point, geometry.toPixel(point), long)
    }

    /**
     * The bounds of what may take a touch going down in some cell of [cells] among [elements], a
     * screen's, as the policy judges a press there (its `Tree.landings` over the cells a touch may
     * go down in, [ScreenPixels.region]): at each cell, the innermost elements there that take it
     * ([long]: a long press), else the smallest element there; none where no element is.
     */
    fun takers(
        elements: List<UiElement>,
        cells: Bounds,
        long: Boolean,
    ): List<Bounds> {
        val taking = LinkedHashSet<Int>()
        for (x in cells.left..cells.right) {
            for (y in cells.top..cells.bottom) {
                val cell = Target.Point(x, y)
                val holds = { i: Int -> elements[i].bounds.holds(cell) }
                taking += innermost(elements, long, holds).ifEmpty { listOfNotNull(fallback(elements, holds)) }
            }
        }
        return taking.map { elements[it].bounds }
    }

    /**
     * Indices of the [elements] that take a touch ([long]: a long press) where [contains] says they
     * hold it, and have no such element below them, each [UiElement.parent] up.
     */
    private fun innermost(
        elements: List<UiElement>,
        long: Boolean,
        contains: (Int) -> Boolean,
    ): List<Int> {
        val byRef = elements.withIndex().associate { (i, element) -> element.ref to i }
        val takes = BooleanArray(elements.size) { takes(elements[it].states, long) && contains(it) }
        val outer = BooleanArray(elements.size)
        for (taker in elements.indices.filter { takes[it] }) {
            var at = elements[taker].parent?.let(byRef::get)
            while (at != null && !outer[at]) {
                outer[at] = true
                at = elements[at].parent?.let(byRef::get)
            }
        }
        return elements.indices.filter { takes[it] && !outer[it] }
    }

    private fun takes(
        states: Set<ElementState>,
        long: Boolean,
    ): Boolean =
        (ElementState.CLICKABLE in states || (long && ElementState.LONG_CLICKABLE in states)) &&
            ElementState.DISABLED !in states

    /**
     * Whether the element the policy judges at [touch] on [screen] when none there takes it is
     * the one the touch would reach on [read], saying the same: on the fresh read, among the
     * elements the screen's detail shows, at the touch's pixel.
     */
    private fun sameFallback(
        screen: Seen,
        carried: List<ElementRef?>,
        read: TreeRead,
        touch: Touch,
    ): Boolean {
        val then = said(screen.elements, { screen.elements[it].ref }) { screen.elements[it].bounds.holds(touch.point) }
        val shown = read.elements.indices.filter { screen.detail == SnapshotDetail.FULL || read.elements[it].brief }
        val x = touch.pixel.x.toInt()
        val y = touch.pixel.y.toInt()
        val refs = { i: Int -> carried[shown[i]] }
        val now = said(read.provisional(screen.detail), refs) { read.elements[shown[it]].pixels.contains(x, y) }
        return then == now
    }

    /**
     * The element of [read] the policy judges at [touch] when none there takes it, on a screen of
     * [detail]: of the elements that detail shows, the one [fallback] gives at the touch's pixel;
     * `null` when none holds it.
     */
    private fun fallbackOn(
        read: TreeRead,
        detail: SnapshotDetail,
        touch: Touch,
    ): Int? {
        val shown = read.elements.indices.filter { detail == SnapshotDetail.FULL || read.elements[it].brief }
        val x = touch.pixel.x.toInt()
        val y = touch.pixel.y.toInt()
        return fallback(read.provisional(detail)) { read.elements[shown[it]].pixels.contains(x, y) }?.let(shown::get)
    }

    /**
     * What the policy reads of the element [fallback] gives among [elements] ([contains]): who it
     * is ([refOf]), its name and value, and the names inside it ([namesInside]); `null` when none
     * holds the touch.
     */
    private fun said(
        elements: List<UiElement>,
        refOf: (Int) -> ElementRef?,
        contains: (Int) -> Boolean,
    ): List<Any?>? {
        val at = fallback(elements, contains) ?: return null
        val element = elements[at]
        return listOf(refOf(at), element.name, element.value) + namesInside(elements, at)
    }

    /**
     * The names inside the element [at] of [elements], at any depth in reading order, as the policy
     * reads them (`Elements.content`): other controls inside that do not cover its center are left
     * out, with what is inside them.
     */
    private fun namesInside(
        elements: List<UiElement>,
        at: Int,
    ): List<String> {
        val children = elements.indices.groupBy { elements[it].parent }
        val center = elements[at].bounds.center()
        val inside = ArrayList<Int>()
        val queue = ArrayDeque(listOf(at))
        while (queue.isNotEmpty()) {
            for (child in children[elements[queue.removeFirst()].ref].orEmpty()) {
                val separate = takes(elements[child].states, long = false) && !elements[child].bounds.holds(center)
                if (!separate) {
                    queue.addLast(child)
                    inside += child
                }
            }
        }
        return inside.sorted().mapNotNull { elements[it].name?.takeIf(String::isNotBlank) }
    }
}

/**
 * The smallest of [elements] holding the touch ([contains]), the first in reading order of equal
 * ones; `null` when none holds it.
 */
private fun fallback(
    elements: List<UiElement>,
    contains: (Int) -> Boolean,
): Int? = elements.indices.filter(contains).minByOrNull { area(elements[it].bounds) }

private fun area(bounds: Bounds): Long = (bounds.right - bounds.left + 1).toLong() * (bounds.bottom - bounds.top + 1)

/** Whether these 0–999 bounds hold [point], edges included. */
private fun Bounds.holds(point: Target.Point): Boolean = point.x in left..right && point.y in top..bottom

/** Which of the windows a touch may land on ([TreeRead.touchWindows], top-most first) a touch reaches. */
internal object TouchWindows {
    /**
     * The windows of [windows] a touch at [pixel] may go to, top-most first: each one above whose
     * place is not known ([TouchWindow.located]), then the top-most one taking touches at the
     * pixel, when there is one. A window known to take no touches there is not among them.
     */
    fun at(
        windows: List<TouchWindow>,
        pixel: PixelPoint,
    ): List<TouchWindow> {
        val x = pixel.x.toInt()
        val y = pixel.y.toInt()
        val first = windows.indexOfFirst { it.located && it.area.contains(x, y) }
        val above = if (first < 0) windows else windows.subList(0, first)
        return above.filterNot(TouchWindow::located) + listOfNotNull(windows.getOrNull(first))
    }

    /**
     * The window a touch at [pixel] goes to when that is known: the top-most one taking touches
     * there, with no window above it whose place is not known; `null` when there is none.
     */
    fun hit(
        windows: List<TouchWindow>,
        pixel: PixelPoint,
    ): TouchWindow? = at(windows, pixel).singleOrNull()?.takeIf(TouchWindow::located)
}
