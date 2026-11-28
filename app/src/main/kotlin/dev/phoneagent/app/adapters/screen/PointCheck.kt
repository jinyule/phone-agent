package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiElement

/**
 * A screen an action was planned or judged on, as a touch is checked against a fresh read: its
 * [elements] (refs and parents as the snapshot shows them), the windows a touch could land on,
 * top-most first ([windows]), how the elements of the fresh read are told for its own ([pairing],
 * the one [RefCarrier.pair] gives), the [detail] the screen was read at, and where each of its
 * elements lay in pixels ([pixels], by ref).
 */
internal class Seen(
    val elements: List<UiElement>,
    val windows: List<TouchWindow>,
    val pairing: RefCarrier.Pairing,
    val detail: SnapshotDetail,
    val pixels: Map<ElementRef, Rect>,
) {
    /** For each element of the fresh read, the ref of this screen's element it is, or `null` for none. */
    val carried: List<ElementRef?> get() = pairing.carried

    /** How to make one. */
    companion object {
        /** [observed] with [pairing], the pairing of the fresh read with it. */
        fun of(
            observed: Observed,
            pairing: RefCarrier.Pairing,
        ): Seen = Seen(observed.snapshot.elements, observed.windows, pairing, observed.detail, observed.pixels)
    }
}

/**
 * A touch about to be made, aimed at [point] (0–999) of a fresh read and made at [pixel], the one
 * whole pixel [DisplayGeometry.toPixel] gives that point; [long] for a long press. A tap's point is
 * its own; a gesture pressed by ref is aimed at the center of the element, whose bounds are the
 * same on the fresh read as on every screen the ref was found on ([RefMatcher]), so the point is
 * the same on each.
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
 * divider, a status or navigation bar, a window whose root cannot be read; on the fresh read, the
 * keyboard and this app's windows are told apart first, as above). Else these are compared with
 * each screen (MOVED when one differs):
 * - the innermost elements at the touch that take it: the elements containing it that take a
 *   click (a long press: a click or a long click) and are not disabled, with no other such element
 *   below them. On each screen they are found at [Touch.point] as the policy finds them there (its
 *   `Tree.under`, edges of the 0–999 bounds included); on the fresh read, at [Touch.pixel] in
 *   display pixels, where the touch is made. Those of the fresh read are told for the screen's by
 *   its [Seen.carried]; those it pairs with nothing must be, as a whole, the rest of the screen's,
 *   alike by [Unpaired]: a text changing elsewhere in the window (a clock) renumbers the element at
 *   the touch with the rest of the window. A pixel on the edge of an element whose 0–999 bounds
 *   hold the point, but whose pixels do not hold the pixel, differs too: the touch would not reach
 *   what the policy judged there. Every element that takes a touch is shown at every
 *   [SnapshotDetail], so the detail a screen was read at changes nothing here;
 * - with none on either, what the policy judges in their stead (`Tree.under`'s fallback): the
 *   smallest element there, among those the screen's [Seen.detail] shows (the first in reading
 *   order of equal ones), told by the pairing as well, with its name and value and the names inside
 *   it as the policy reads them (`Elements.content`), or, paired with nothing, alike by
 *   [Unpaired]. A view taking touches without saying so (a touch listener, a Compose pointer
 *   input, a WebView) is judged as that element: "Cancel" become "Pay now" there would be touched
 *   otherwise;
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
 * same point are both judged, the strictest verdict holding.
 */
internal object PointCheck {
    /**
     * Why [touch] would not reach on [read] what each of [screens] shows at its point: KEYBOARD,
     * COVERED, MOVED; `null` when it would, or when it may reach a window of [ownPackage], this
     * app, which is refused before ([Aims.ownAt]).
     */
    fun check(
        screens: List<Seen>,
        read: TreeRead,
        touch: Touch,
        ownPackage: String,
    ): StaleReason? {
        val window = TouchWindows.hit(read.touchWindows, touch.pixel)
        val x = touch.pixel.x.toInt()
        val y = touch.pixel.y.toInt()
        val now = innermost(read.elements.map { it.element }, touch.long) { read.elements[it].pixels.contains(x, y) }
        val holds =
            screens.all { screen ->
                val then = innermost(screen.elements, touch.long) { screen.elements[it].bounds.holds(touch.point) }
                val same = sameTakers(screen, then, read, now)
                val sameWindow = window != null && TouchWindows.hit(screen.windows, touch.pixel)?.id == window.id
                same && sameWindow && (then.isNotEmpty() || sameFallback(screen, read, touch))
            }
        // What the policy judged there, on the fresh read, comes from the window the touch goes to:
        // one of the elements taking the touch, else, on each screen, the one judged in their
        // stead, when there is one.
        val inWindow = { i: Int -> read.elements[i].place.windowId == window?.id }
        val fromWindow =
            if (now.isNotEmpty()) {
                now.any(inWindow)
            } else {
                screens.all { fallbackOn(read, it.detail, touch)?.let(inWindow) != false }
            }
        val windows = listOf(read.touchWindows) + screens.map(Seen::windows)
        return when {
            Aims.ownAt(read, touch.pixel, ownPackage) -> null
            window?.keyboard == true -> StaleReason.KEYBOARD
            windows.any { covered(it, touch.pixel) } -> StaleReason.COVERED
            !holds -> StaleReason.MOVED
            !fromWindow -> StaleReason.COVERED
            else -> null
        }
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

    /** Whether a touch at [pixel] may go to a window of [windows] whose tree the read did not walk. */
    private fun covered(
        windows: List<TouchWindow>,
        pixel: PixelPoint,
    ): Boolean = TouchWindows.at(windows, pixel).any { !it.tree }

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

    /**
     * Whether the elements taking the touch on [screen] ([then], its indices) are those taking it
     * on [read] ([now]): one the pairing tells for an element of the screen is that one, which
     * must be among [then]; the rest of [now] must be, as a whole, the rest of [then], by
     * [Unpaired.alike].
     */
    private fun sameTakers(
        screen: Seen,
        then: List<Int>,
        read: TreeRead,
        now: List<Int>,
    ): Boolean {
        val told = now.mapNotNull { screen.carried[it] }.toSet()
        val rest = then.filter { screen.elements[it].ref !in told }
        val thenRefs = then.map { screen.elements[it].ref }.toSet()
        return thenRefs.containsAll(told) &&
            Unpaired.alike(screen, rest, read, now.filter { screen.carried[it] == null })
    }

    /**
     * Whether the element the policy judges at [touch] on [screen] when none there takes it is
     * the one the touch would reach on [read], saying the same: on the fresh read, among the
     * elements the screen's detail shows, at the touch's pixel. One the pairing tells for an
     * element of the screen must be that one, with the same name, value and names inside it;
     * one it tells for none must be the screen's by [Unpaired.alike].
     */
    private fun sameFallback(
        screen: Seen,
        read: TreeRead,
        touch: Touch,
    ): Boolean {
        val then = fallback(screen.elements) { screen.elements[it].bounds.holds(touch.point) }
        val now = fallbackOn(read, screen.detail, touch)
        val told = now?.let(screen.carried::get)
        return when {
            then == null || now == null -> then == now
            told == null -> Unpaired.alike(screen, listOf(then), read, listOf(now))
            else -> told == screen.elements[then].ref && sameContent(screen, then, read, now)
        }
    }

    /**
     * Whether element [then] of [screen] and element [now] of [read] say the same as the policy
     * reads them: name, value and the names inside (the fresh one as the screen's detail shows
     * the read).
     */
    private fun sameContent(
        screen: Seen,
        then: Int,
        read: TreeRead,
        now: Int,
    ): Boolean {
        val shown = Shown(read, screen.detail)
        return content(screen.elements, then) == shown.at(now)?.let { content(shown.elements, it) }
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
        val shown = Shown(read, detail)
        val x = touch.pixel.x.toInt()
        val y = touch.pixel.y.toInt()
        return fallback(shown.elements) { read.elements[shown.reads[it]].pixels.contains(x, y) }?.let(shown.reads::get)
    }

    /**
     * The smallest of [elements] holding the touch ([contains]), the first in reading order of
     * equal ones; `null` when none holds it.
     */
    private fun fallback(
        elements: List<UiElement>,
        contains: (Int) -> Boolean,
    ): Int? = elements.indices.filter(contains).minByOrNull { area(elements[it].bounds) }

    /** What the policy reads of element [at] of [elements]: its name and value, and the names inside it. */
    private fun content(
        elements: List<UiElement>,
        at: Int,
    ): List<Any?> = listOf(elements[at].name, elements[at].value) + namesInside(elements, at)
}

/**
 * Elements of a fresh read the pairing tells for none of a screen's ([RefCarrier.Pairing.unpaired]),
 * checked against those of the screen no node of the read is paired with
 * ([RefCarrier.Pairing.unclaimed]). A text changing elsewhere in a window (a clock, a countdown, a
 * progress) changes the context the window's elements are paired by, so that one may pair with
 * nothing though it is the same element; it is still taken for that one when the two say all the
 * policy reads of them alike: role, name, value, hint, 0–999 bounds, states, whether secret,
 * window, view id and the names inside it, and their pixels on the display too. One the pairing
 * gives another element, or a node the read left out, is never taken for any; nor is an element
 * of the screen a node of the read is paired with: that one lies elsewhere now.
 */
private object Unpaired {
    /**
     * Whether the elements [now] (indices in [read]) are, as a whole, the elements [then]
     * (indices in [screen]'s elements): each of [now] unpaired, each of [then] unclaimed, and
     * alike one for one (the fresh ones as the screen's detail shows the read). Both empty: they
     * are.
     */
    fun alike(
        screen: Seen,
        then: List<Int>,
        read: TreeRead,
        now: List<Int>,
    ): Boolean {
        val shown = Shown(read, screen.detail)
        val loose =
            now.all { it in screen.pairing.unpaired } &&
                then.all { screen.elements[it].ref in screen.pairing.unclaimed }
        val before = then.map { said(screen.elements, it, screen.pixels[screen.elements[it].ref]) }
        val after = now.map { i -> shown.at(i)?.let { said(shown.elements, it, read.elements[i].pixels) } }
        return loose && before.groupingBy { it }.eachCount() == after.groupingBy { it }.eachCount()
    }

    /** All the policy reads of element [at] of [elements], but its ref and parent, with its [pixels]. */
    private fun said(
        elements: List<UiElement>,
        at: Int,
        pixels: Rect?,
    ): List<Any?> =
        with(elements[at]) { listOf(role, name, value, hint, bounds, states, secret, window, resourceId, pixels) } +
            namesInside(elements, at)
}

/**
 * The elements of [read] a screen of [detail] shows ([elements], with the read's provisional
 * refs, [TreeRead.provisional]), and for each the index in the read of its element ([reads]).
 */
private class Shown(
    read: TreeRead,
    detail: SnapshotDetail,
) {
    val reads: List<Int> = read.elements.indices.filter { detail == SnapshotDetail.FULL || read.elements[it].brief }
    val elements: List<UiElement> = read.provisional(detail)
    private val index = reads.withIndex().associate { (n, i) -> i to n }

    /** Where element [i] of the read is among [elements], or `null` when the detail does not show it. */
    fun at(i: Int): Int? = index[i]
}

private fun takes(
    states: Set<ElementState>,
    long: Boolean,
): Boolean =
    (ElementState.CLICKABLE in states || (long && ElementState.LONG_CLICKABLE in states)) &&
        ElementState.DISABLED !in states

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
