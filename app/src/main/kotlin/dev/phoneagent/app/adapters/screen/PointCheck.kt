package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiElement

/**
 * A screen an action was planned or judged on, as a touch is checked against a fresh read: its
 * [elements] (refs and parents as the snapshot shows them), the windows a touch could land on,
 * top-most first ([windows]), and, for each element of the fresh read, the ref of its element
 * that one is ([carried], the pairing [RefCarrier.pair] gives), or `null` for none.
 */
internal class Seen(
    val elements: List<UiElement>,
    val windows: List<TouchWindow>,
    val carried: List<ElementRef?>,
)

/**
 * A touch about to be made at [point] (0–999) of a fresh read, at [pixel] on the display; [long]
 * for a long press. A tap's point is its own; a gesture pressed by ref is made at the center of
 * the element, whose bounds are the same on the fresh read as on every screen the ref was found
 * on ([RefMatcher]), so the point is the same on each.
 */
internal class Touch(
    val point: Target.Point,
    val pixel: PixelPoint,
    val long: Boolean,
)

/**
 * Whether a touch would reach now what the screens it was planned and judged on show at its point
 * (phase1 §3.3 "和 PolicyEngine 对齐"). A touch that would land on the soft keyboard is never
 * made (KEYBOARD), whatever those screens showed: the policy judges what lies under the keyboard,
 * never its keys. Else two things are compared with each screen (MOVED when one differs):
 * - the innermost elements at [Touch.point] that take the touch: the elements containing it,
 *   edges included, that take a click (a long press: a click or a long click) and are not
 *   disabled, with no other such element below them, as the policy finds them (its `Tree.under`,
 *   without its fallback to the smallest element there, which takes no touch). Those of the fresh
 *   read are told for the screen's by its [Seen.carried]: one it pairs with nothing differs from
 *   any. Every element that takes a touch is shown at every [SnapshotDetail], so the detail a
 *   screen was read at changes nothing here;
 * - the top-most window containing [Touch.pixel], by id, among every window a touch may land on
 *   ([TreeRead.touchWindows]): a window that came up over the place since, even one that takes
 *   nothing there, gets the touch.
 */
internal object PointCheck {
    /**
     * Why [touch] would not reach on [read] what each of [screens] shows at its point: KEYBOARD,
     * MOVED; `null` when it would.
     */
    fun check(
        screens: List<Seen>,
        read: TreeRead,
        touch: Touch,
    ): StaleReason? {
        val window = windowAt(read.touchWindows, touch.pixel)
        if (window?.keyboard == true) return StaleReason.KEYBOARD
        val now = innermost(read.elements.map { it.element }, touch)
        val holds =
            screens.all { screen ->
                val then = innermost(screen.elements, touch)
                val same = then.map { screen.elements[it].ref }.toSet() == now.map { screen.carried[it] }.toSet()
                same && windowAt(screen.windows, touch.pixel)?.id == window?.id
            }
        return if (holds) null else StaleReason.MOVED
    }

    /**
     * The touch [Actuator.tap] makes at the center of [element] when no element takes the press;
     * [long] for a long press.
     */
    fun center(
        element: ReadElement,
        long: Boolean,
    ): Touch =
        Touch(
            element.element.bounds.center(),
            PixelPoint(element.pixels.exactCenterX(), element.pixels.exactCenterY()),
            long,
        )

    /**
     * Indices of the [elements] containing [touch]'s point that take it and have no such element
     * below them, each [UiElement.parent] up.
     */
    private fun innermost(
        elements: List<UiElement>,
        touch: Touch,
    ): List<Int> {
        val byRef = elements.withIndex().associate { (i, element) -> element.ref to i }
        val takes = BooleanArray(elements.size) { takesAt(elements[it], touch) }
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

    private fun takesAt(
        element: UiElement,
        touch: Touch,
    ): Boolean {
        val states = element.states
        val takes = ElementState.CLICKABLE in states || (touch.long && ElementState.LONG_CLICKABLE in states)
        val bounds = element.bounds
        return takes &&
            ElementState.DISABLED !in states &&
            touch.point.x in bounds.left..bounds.right &&
            touch.point.y in bounds.top..bounds.bottom
    }

    /** The first of [windows] (top-most first) containing [pixel], or `null`. */
    private fun windowAt(
        windows: List<TouchWindow>,
        pixel: PixelPoint,
    ): TouchWindow? = windows.firstOrNull { it.bounds.contains(pixel.x.toInt(), pixel.y.toInt()) }
}
