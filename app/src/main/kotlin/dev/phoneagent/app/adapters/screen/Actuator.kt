package dev.phoneagent.app.adapters.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Direction
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * Taps, scrolls, swipes and keys on one display, each with its fallback chain (phase1 §3.3):
 * node action first, then a display-targeted accessibility gesture, except that a press given to
 * a node is that node's action only ([tap]). Injection through the privileged helper is the third
 * level from M2 ([InputInjector]).
 *
 * On the agent display ([SurfaceKind.AGENT]) no accessibility gesture is used: whether one really
 * goes to the display it names is up to the ROM, and one that went to the main display would touch
 * the user's screen. Touches there are the helper's injection only, which never reaches the main
 * display; HOME fails, there being no home screen there; ENTER is the field's own IME action only,
 * the service's input connection may be bound to the user's field on the main display.
 *
 * @param ownAt whether a pixel lies on this app's own UI; no gesture or injected stroke starts there.
 */
internal class Actuator(
    private val host: ScreenHost,
    surface: SurfaceRef,
    private val geometry: DisplayGeometry,
    private val timings: ScreenTimings,
    private val injector: InputInjector?,
    private val ownAt: (PixelPoint) -> Boolean,
) {
    private val displayId = surface.displayId
    private val agentDisplay = surface.kind == SurfaceKind.AGENT

    /** Result of one actuation. */
    sealed interface Result {
        /**
         * Performed; [via] names the level that did it (for logs and tests). [settled] when the
         * display was already seen to change and settle.
         */
        data class Done(
            val via: Via,
            val settled: Boolean = false,
        ) : Result

        /**
         * Not done as requested: it may have partly happened, or whether it happened cannot be
         * told; [reason] says what is known, for the model, in English.
         */
        data class NotDone(
            val reason: String,
        ) : Result

        /** Not performed: it would have touched this app's own UI. */
        data object Refused : Result

        /**
         * Not performed: a look just before the touch ([LastLook]) found it would no longer reach
         * what was checked, for [reason].
         */
        data class Stale(
            val reason: StaleReason,
        ) : Result
    }

    /** Which fallback level performed an action. */
    enum class Via { NODE, GESTURE, INJECTED }

    /**
     * Taps (or long-presses) an element: the click (long click) action of [press], the node the
     * press goes to ([NodeActions.pressTarget]), else, with none, a gesture at [center], the pixel
     * at the element's center cell the caller checked first for what takes a touch there
     * ([PointCheck.center]), the touch the policy judged the press by (`ActionRun.press`). A press
     * given to [press] is never followed by a gesture (ADR 2026-11-12-no-touch-after-refused-press):
     * the policy judged [press], not what a touch at the center would reach (a sibling over it, a
     * window come since). Apps may answer the action `false` although it ran, so a `false` after
     * which [probe] sees a change is done; any other `false` is [Result.NotDone], saying it may have
     * happened when the answer took [ScreenTimings.clickUncertainMs] or longer (the platform gave up
     * waiting), else that the app refused it. The touch may come back for a `false` answered quickly
     * (M2) only once the policy authorizes what it reaches: what takes a touch at the center is
     * [press] itself, or the policy authorized it first and the pairing and the window at the center
     * are checked again before the touch. A center merely unchanged since the plan is not enough: a
     * sibling over it may have been there all along.
     */
    suspend fun tap(
        center: PixelPoint,
        press: AccessibilityNodeInfo?,
        long: Boolean,
        probe: ClickProbe,
        look: LastLook,
    ): Result {
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        if (press == null) return tapAt(center, long, look)
        val asked = probe.nowMs()
        val clicked = press.performAction(action)
        val answeredInMs = probe.nowMs() - asked
        return when {
            clicked -> {
                Result.Done(Via.NODE)
            }

            probe.changed() -> {
                Result.Done(Via.NODE, settled = true)
            }

            answeredInMs >= timings.clickUncertainMs -> {
                Result.NotDone(
                    "the app took $answeredInMs ms to answer the click, so it may have happened; " +
                        "it was not repeated, look at the screen before trying again",
                )
            }

            else -> {
                val what = if (long) "long press" else "click"
                Result.NotDone(
                    "the app refused the $what and nothing changed; it was not made up for with a touch. " +
                        "If it still needs pressing, tap its coordinates instead: that tap is checked for " +
                        "what lies at that point",
                )
            }
        }
    }

    /**
     * Taps (or long-presses) the pixel [point] with a gesture, after [look] found it still
     * reaches what was checked there, just before the touch and again before the helper makes it
     * for a gesture the system refused. A long press is held for longer than the display takes to
     * long-press ([ScreenTimings.holdOf]); where that is longer than a touch may be held, none is
     * made ([HELD_TOO_LONG]): let go sooner it would be a tap, which the policy did not judge.
     */
    suspend fun tapAt(
        point: PixelPoint,
        long: Boolean,
        look: LastLook,
    ): Result {
        val hold =
            (if (long) timings.holdOf(geometry.touch) else timings.tapMs) ?: return Result.NotDone(HELD_TOO_LONG)
        return gesture(Stroke(listOf(clamp(point)), startMs = 0, durationMs = hold), "tap", look)
    }

    /**
     * Swipes from [from] to [to] in [durationMs], after [look] found it may still be made at
     * [from]. Both ends are kept on the display. A swipe judged by the press [rules] (one the
     * model asked for; `null` for the port's own, a scroll's) that then ends where it starts, or
     * within the touch slop of it, on the whole pixels the touch goes down and up on, is a tap or
     * a long press there ([withinSlop]), not the swipe that was judged, and is not made, by any
     * level ([SWIPE_IN_SLOP]).
     */
    suspend fun swipe(
        from: PixelPoint,
        to: PixelPoint,
        durationMs: Long,
        look: LastLook = LastLook.NONE,
        rules: PressRules? = null,
    ): Result {
        val down = clamp(from)
        val up = clamp(to)
        return if (rules != null && withinSlop(down, up, geometry, rules)) {
            Result.NotDone(SWIPE_IN_SLOP)
        } else {
            gesture(Stroke(listOf(down, up), startMs = 0, durationMs = durationMs), "swipe", look)
        }
    }

    /**
     * Scrolls [container] (or the screen when `null`) so that content in [direction] comes into
     * view: the container's directional scroll action, else a swipe inside it.
     */
    suspend fun scroll(
        container: NodeTarget?,
        direction: Direction,
    ): Result {
        val node = container?.node
        val scrolled = node?.let { n -> NodeActions.scrollActionFor(n, direction)?.let(n::performAction) } == true
        val area = if (scrolled) null else scrollArea(container?.pixels)
        return when {
            scrolled -> {
                Result.Done(Via.NODE)
            }

            area == null -> {
                Result.NotDone("no room to swipe for a scroll")
            }

            else -> {
                val (from, to) = NodeActions.scrollSwipe(area, direction)
                swipe(from, to, timings.scrollSwipeMs)
            }
        }
    }

    /**
     * Presses [key]. BACK and HOME are global actions on the main display and need the privileged
     * helper elsewhere; ENTER is the IME action of [focusedField].
     */
    suspend fun key(
        key: SystemKey,
        focusedField: AccessibilityNodeInfo?,
    ): Result =
        when (key) {
            SystemKey.BACK -> {
                global(key, AccessibilityService.GLOBAL_ACTION_BACK)
            }

            SystemKey.HOME -> {
                if (agentDisplay) {
                    Result.NotDone(
                        NO_HOME,
                    )
                } else {
                    global(key, AccessibilityService.GLOBAL_ACTION_HOME)
                }
            }

            SystemKey.ENTER -> {
                enter(focusedField)
            }
        }

    /**
     * Sends the IME action (search, send, done…) of [field]: the field's own, else, on the main
     * display, through the keyboard's connection bound to it.
     */
    suspend fun enter(field: AccessibilityNodeInfo?): Result =
        when {
            field == null -> Result.NotDone("no focused text field to press enter in")
            NodeActions.imeEnter(field) || (!agentDisplay && imeConnectionEnter(field)) -> Result.Done(Via.NODE)
            else -> Result.NotDone("the focused field has no keyboard action; tap the send or search button instead")
        }

    private suspend fun imeConnectionEnter(field: AccessibilityNodeInfo): Boolean {
        // Only a connection bound to the field: its editor is the field's app's, and the field has focus.
        val ime =
            host.imeConnection()?.takeIf { field.isFocused && it.editorPackage == field.packageName?.toString() }
                ?: return false
        // The connection was looked up once the field did not take the action: a stop then ends it here.
        currentCoroutineContext().ensureActive()
        return ime.performEditorAction()
    }

    private suspend fun global(
        key: SystemKey,
        action: Int,
    ): Result =
        if (displayId == Display.DEFAULT_DISPLAY) {
            val pressed = host.performGlobalAction(action)
            if (pressed) Result.Done(Via.NODE) else Result.NotDone("the system refused the ${key.name} key")
        } else {
            val injected = injector?.key(displayId, key) == true
            if (injected) {
                Result.Done(Via.INJECTED)
            } else {
                Result.NotDone("${key.name} on a background display needs the privileged helper")
            }
        }

    /**
     * Makes [stroke] by the first level that takes it: an accessibility gesture, else the helper;
     * on the agent display, the helper only. A [look] is taken just before the first level. The
     * gesture goes by the system's answer ([GestureAnswer]):
     * - completed, it is done;
     * - refused, nothing was sent: [look] is taken again, and one that finds the touch would no
     *   longer reach what was checked makes no touch ([Result.Stale]); else the helper makes it;
     * - cancelled after the system took it, or not answered within the stroke's time and
     *   [ScreenTimings.gestureSlackMs], it may have happened: it is never made again, and the
     *   result says so ([Result.NotDone]).
     */
    private suspend fun gesture(
        stroke: Stroke,
        what: String,
        look: LastLook = LastLook.NONE,
    ): Result {
        val start = stroke.points.first()
        val held = if (ownAt(start)) Result.Refused else look.at(start)?.let { stale(what, start, it) }
        if (held != null) return held
        // A stop that came while the display was looked at ends it here, nothing sent.
        currentCoroutineContext().ensureActive()
        // The agent display takes no accessibility gesture, only the helper's injection: nothing
        // is sent, as for a refused one.
        val answer =
            if (agentDisplay) {
                GestureAnswer.REFUSED
            } else {
                val limitMs = stroke.startMs + stroke.durationMs + timings.gestureSlackMs
                // In flight until its answer was seen or its limit passed; stopped while waiting, it
                // stays in flight until its limit.
                val flight = host.gestureFlights.begin(displayId, limitMs)
                withTimeoutOrNull(limitMs) {
                    host.dispatchStrokes(displayId, listOf(stroke))
                }.also { flight.end() }
            }
        // On the agent display nothing came in between since the look just taken.
        val again = if (answer == GestureAnswer.REFUSED && !agentDisplay) look.at(start) else null
        return when {
            answer == GestureAnswer.COMPLETED -> {
                Result.Done(Via.GESTURE)
            }

            answer == GestureAnswer.CANCELLED -> {
                mayHaveHappened(
                    "the system cancelled the $what gesture after taking it",
                )
            }

            answer == null -> {
                mayHaveHappened("the $what gesture did not end in time")
            }

            again != null -> {
                stale(what, start, again)
            }

            else -> {
                // As before the system's: a stop while the display was looked at again ends it.
                currentCoroutineContext().ensureActive()
                injected(injector, displayId, stroke, what, agentDisplay)
            }
        }
    }

    private fun clamp(point: PixelPoint): PixelPoint =
        PixelPoint(point.x.coerceIn(0f, geometry.width - 1f), point.y.coerceIn(0f, geometry.height - 1f))

    /** Area a scroll swipe may use: [container] (or the display) minus the status and navigation bar strips. */
    private fun scrollArea(container: Rect?): Rect? {
        val safe = NodeActions.safeArea(geometry)
        val area = Rect(container ?: geometry.pixels)
        val fits =
            area.intersect(safe) && area.width() >= NodeActions.MIN_SWIPE_PX &&
                area.height() >= NodeActions.MIN_SWIPE_PX
        return area.takeIf { fits }
    }

    private companion object {
        /**
         * HOME on the agent display: there is no launcher there, the model switches apps itself.
         */
        const val NO_HOME = "there is no home screen on the background display; use phone_launch to switch apps"

        /**
         * A swipe that, on the display's pixels, ends within the touch slop of where it starts
         * ([swipe]): fixed text, saying nothing of the screen.
         */
        const val SWIPE_IN_SLOP =
            "on the display this swipe ends within the touch slop of where it starts, which makes it a " +
                "tap or a long press there, so it was not made; use phone_tap for those"

        /**
         * A long press the display would take for a tap ([tapAt]): fixed text, saying nothing of the
         * screen, with what is left to do. An element shown as taking long presses is given its own
         * long click, which no delay holds up ([tap]).
         */
        const val HELD_TOO_LONG =
            "the device's touch-and-hold delay is longer than a touch can be held here, so a long press " +
                "would be a tap; it was not made, and trying again will not help. An element marked 可长按 " +
                "can still be long-pressed by its ref"
    }
}

/**
 * Whether a swipe from [down] to [up], both on the display of [geometry], ends where it starts or
 * within the slop of it by [rules] ([PressRules.withinSlopInPixels]) once both are rounded to the
 * whole pixels the touch goes down and up on. A display that does not say how it takes touches is
 * taken to have no touch slop of its own, so that only [PressRules.slop] counts; one too small to
 * say one of ([TouchSurface.MIN_SIDE_PX]) only by its ends, and no [TouchSurface] is made for it.
 */
private fun withinSlop(
    down: PixelPoint,
    up: PixelPoint,
    geometry: DisplayGeometry,
    rules: PressRules,
): Boolean {
    val dx = up.x.roundToInt() - down.x.roundToInt()
    val dy = up.y.roundToInt() - down.y.roundToInt()
    if (dx == 0 && dy == 0) return true
    val sized = geometry.width >= TouchSurface.MIN_SIDE_PX && geometry.height >= TouchSurface.MIN_SIDE_PX
    val touch =
        geometry.touch ?: if (sized) TouchSurface(geometry.width, geometry.height, 0, rules.longPressMs) else null
    return touch?.let { rules.withinSlopInPixels(dx, dy, it) } == true
}

/**
 * [stroke] made on [displayId] by the [helper], when there is one; [what] it is, on the agent
 * display when [agentDisplay].
 */
private suspend fun injected(
    helper: InputInjector?,
    displayId: Int,
    stroke: Stroke,
    what: String,
    agentDisplay: Boolean,
): Actuator.Result =
    if (helper?.stroke(displayId, stroke) == true) {
        Actuator.Result.Done(Actuator.Via.INJECTED)
    } else {
        notInjected(what, agentDisplay, helper = helper != null)
    }

/** A gesture that may have happened, for the reason [why] says: it is not made again. */
private fun mayHaveHappened(why: String): Actuator.Result.NotDone =
    Actuator.Result.NotDone(
        "$why, so it may have happened; it was not made again. Look at the screen before trying again",
    )

/**
 * A [what] neither the system nor the helper made, on the agent display when [agentDisplay];
 * [helper] when there is one.
 */
private fun notInjected(
    what: String,
    agentDisplay: Boolean,
    helper: Boolean,
): Actuator.Result.NotDone =
    Actuator.Result.NotDone(
        when {
            agentDisplay && !helper -> "the $what needs the privileged helper on the background display"
            agentDisplay -> "the privileged helper did not inject the $what"
            else -> "the $what gesture was not accepted by the system"
        },
    )

/** Logs that the [what] at [at] is stale just before it, for [reason], and says so. */
private fun stale(
    what: String,
    at: PixelPoint,
    reason: StaleReason,
): Actuator.Result {
    // Only the pixel and the reason: nothing of what the screen shows.
    Log.i(AndroidScreen.TAG, "the $what at (${at.x.toInt()},${at.y.toInt()}) is stale just before it: $reason")
    return Actuator.Result.Stale(reason)
}

/**
 * A look at the display just before a touch at a pixel is made ([Actuator.tapAt]): why it must
 * not be made now, or `null`.
 */
internal fun interface LastLook {
    /** Why a touch at [pixel] must not be made now, or `null`. */
    fun at(pixel: PixelPoint): StaleReason?

    /** Ways to look. */
    companion object {
        /** No look: the touch is made. */
        val NONE: LastLook = LastLook { null }
    }
}

/** What [Actuator.tap] asks when a node click answered `false`. */
internal interface ClickProbe {
    /** Milliseconds on a monotonic clock. */
    fun nowMs(): Long

    /**
     * Waits a short while for a change the click made (not just anything on the display); once
     * one came, also for the display to settle. Whether one came.
     */
    suspend fun changed(): Boolean
}

/** A node to act on and its bounds in display pixels, clipped to the display. */
internal class NodeTarget(
    val node: AccessibilityNodeInfo,
    val pixels: Rect,
)

/** Where a press by ref goes ([NodeActions.press]). */
internal sealed interface Press {
    /**
     * To [element] of the action's read, the one the planned snapshot gives it to; `null`: a
     * gesture at [center], the pixel checked for it ([PointCheck.center]).
     */
    class To(
        val element: ReadElement?,
        val center: PixelPoint,
    ) : Press

    /**
     * Not made, for [reason]: MOVED, the action's read gives it to another element than the
     * planned snapshot does, or a touch at the center would reach something else there now;
     * KEYBOARD, that touch would land on the soft keyboard; COVERED, on a window the policy never
     * saw into there ([PointCheck]).
     */
    data class Elsewhere(
        val reason: StaleReason,
    ) : Press
}

/** Node-level decisions of [Actuator], free of service state. */
internal object NodeActions {
    /** Smallest side of an area a scroll swipe is drawn in. */
    const val MIN_SWIPE_PX: Int = 40

    private const val PERCENT = 100
    private const val EDGE_TOP = 5
    private const val EDGE_BOTTOM = 6
    private const val SWIPE_SPAN = 30

    /** Ancestors in the snapshot, above the element pressed, that a press may go to. */
    private const val PRESS_ANCESTORS = 8

    /**
     * The element of [read] a press on [element] goes to: [element] itself, else the nearest of its
     * [PRESS_ANCESTORS] ancestors that takes the press (a long click when [long]), is not disabled
     * and covers the center of [element]; `null` when none does, and the press is a gesture there.
     *
     * Ancestors are those of the snapshot [detail] shows of [read] ([TreeRead.project]: each
     * [UiElement.parent] up), not the accessibility tree's: the rule the policy applies to the
     * planned snapshot (on the re-check after an approval, to the screen S′ read for that, at the
     * same detail; phase1 §3.3), and the action's read is at that snapshot's detail. When the
     * screen changed since, so that the read gives the press to another element than either does,
     * [press] does not make it. A node the read leaves out (invisible, too small, or alike to the nearest kept one
     * above) or [detail] does not show gets no node action and is not counted: the limit counts
     * elements of the snapshot, however many accessibility parents lie between, and is the 8 the
     * policy takes.
     * Taking the press and covering the center are judged as the snapshot shows them:
     * [UiElement.states] and the 0–999 [UiElement.bounds], edges included, around the center
     * `((left + right) / 2, (top + bottom) / 2)`.
     */
    fun pressTarget(
        element: ReadElement,
        read: TreeRead,
        detail: SnapshotDetail,
        long: Boolean,
    ): ReadElement? {
        val elements = read.elements
        val above =
            generateSequence(element.parent) { elements[it].parent }
                .filter { detail == SnapshotDetail.FULL || elements[it].brief }
                .map(elements::get)
        return firstTaking(element.element, sequenceOf(element) + above, long) { it.element }
    }

    /**
     * The element of a snapshot showing [elements] a press on its [element] goes to, by the rule of
     * the other [pressTarget], which is the policy's: the ancestors are each [UiElement.parent] up.
     */
    fun pressTarget(
        element: UiElement,
        elements: List<UiElement>,
        long: Boolean,
    ): UiElement? {
        val byRef = elements.associateBy { it.ref }
        return firstTaking(element, generateSequence(element) { it.parent?.let(byRef::get) }, long) { it }
    }

    /**
     * Where a press by ref on [aim] goes in [read], the action's read at [detail]: [Press.To] the
     * element [pressTarget] gives it to in [read] when that is the element the same rule gives it
     * to on the planned snapshot, and on the one the policy judged when that is another
     * ([Aim.AtElement.plans]; both none: [center], the touch at the center of the element, a long
     * press or not ([PointCheck.center]), when it would reach there what each of those screens
     * shows, [PointCheck]; [ownPackage] is this app's), else [Press.Elsewhere]. The fresh element
     * is told for an element of each by that screen's [Planned.carried], the pairing the ref was
     * found by there.
     */
    fun press(
        aim: Aim.AtElement,
        read: TreeRead,
        detail: SnapshotDetail,
        center: Touch,
        ownPackage: String,
    ): Press {
        val long = center.long
        val actual = pressTarget(aim.element, read, detail, long)
        val at = read.elements.indexOfFirst { it === actual }
        val agrees =
            aim.plans.all { planned ->
                val expected = pressTarget(planned.element, planned.elements, long)
                if (actual == null) expected == null else expected != null && planned.carried[at] == expected.ref
            }
        val screens = aim.plans.map(Planned::seen)
        val atCenter = if (actual == null) PointCheck.check(screens, read, center, ownPackage) else null
        return when {
            !agrees -> Press.Elsewhere(StaleReason.MOVED)
            atCenter != null -> Press.Elsewhere(atCenter)
            else -> Press.To(actual, center.pixel)
        }
    }

    /**
     * The first of [chain] (the element pressed, then its ancestors nearest first, as [shown]) that
     * takes the press ([long]: a long click), is not disabled and covers [element]'s center, within
     * [PRESS_ANCESTORS] ancestors.
     */
    private fun <T> firstTaking(
        element: UiElement,
        chain: Sequence<T>,
        long: Boolean,
        shown: (T) -> UiElement,
    ): T? {
        val takes = if (long) ElementState.LONG_CLICKABLE else ElementState.CLICKABLE
        val x = (element.bounds.left + element.bounds.right) / 2
        val y = (element.bounds.top + element.bounds.bottom) / 2
        return chain
            .take(PRESS_ANCESTORS + 1)
            .firstOrNull { candidate ->
                val seen = shown(candidate)
                takes in seen.states &&
                    ElementState.DISABLED !in seen.states &&
                    x in seen.bounds.left..seen.bounds.right &&
                    y in seen.bounds.top..seen.bounds.bottom
            }
    }

    /** `ACTION_IME_ENTER` on [field] when it offers it. */
    fun imeEnter(field: AccessibilityNodeInfo): Boolean {
        val id = AccessibilityAction.ACTION_IME_ENTER.id
        return field.actionList.any { it.id == id } && field.performAction(id)
    }

    /** The scroll action of [node] that reveals content in [direction], or `null` when it offers none. */
    fun scrollActionFor(
        node: AccessibilityNodeInfo,
        direction: Direction,
    ): Int? {
        val offered = node.actionList.map { it.id }.toSet()
        val directional =
            when (direction) {
                Direction.UP -> AccessibilityAction.ACTION_SCROLL_UP.id
                Direction.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN.id
                Direction.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT.id
                Direction.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT.id
            }
        val horizontal = isHorizontal(node)
        val generic =
            when (direction) {
                Direction.DOWN -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD.takeIf { !horizontal }
                Direction.UP -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD.takeIf { !horizontal }
                Direction.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD.takeIf { horizontal }
                Direction.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD.takeIf { horizontal }
            }
        return directional.takeIf { it in offered } ?: generic?.takeIf { it in offered }
    }

    /** Whether [node] scrolls sideways (horizontal scroll views, pagers, one-row grids). */
    fun isHorizontal(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString().orEmpty()
        val info = node.collectionInfo
        return cls.contains("Horizontal") ||
            cls.endsWith("ViewPager") ||
            cls.endsWith("ViewPager2") ||
            (info != null && info.rowCount <= 1 && info.columnCount > 1)
    }

    /** The display minus the strips where the status and navigation bars catch swipes. */
    fun safeArea(geometry: DisplayGeometry): Rect =
        Rect(
            0,
            geometry.height * EDGE_TOP / PERCENT,
            geometry.width,
            geometry.height * (PERCENT - EDGE_BOTTOM) / PERCENT,
        )

    /** Finger path for revealing content in [direction]: the finger moves the opposite way. */
    fun scrollSwipe(
        area: Rect,
        direction: Direction,
    ): Pair<PixelPoint, PixelPoint> {
        val cx = area.exactCenterX()
        val cy = area.exactCenterY()
        val dx = area.width() * SWIPE_SPAN / PERCENT
        val dy = area.height() * SWIPE_SPAN / PERCENT
        return when (direction) {
            Direction.DOWN -> PixelPoint(cx, cy + dy) to PixelPoint(cx, cy - dy)
            Direction.UP -> PixelPoint(cx, cy - dy) to PixelPoint(cx, cy + dy)
            Direction.RIGHT -> PixelPoint(cx + dx, cy) to PixelPoint(cx - dx, cy)
            Direction.LEFT -> PixelPoint(cx - dx, cy) to PixelPoint(cx + dx, cy)
        }
    }
}

/**
 * Input injected by the privileged helper (phase1 §3.5 `injectStroke` / `injectKey`), the last
 * fallback and the only way to press BACK/HOME on a background display. Provided from M2.
 */
internal interface InputInjector {
    /** Injects [stroke] on [displayId]; returns whether it was injected. */
    suspend fun stroke(
        displayId: Int,
        stroke: Stroke,
    ): Boolean

    /** Injects [key] on [displayId]; returns whether it was injected. */
    suspend fun key(
        displayId: Int,
        key: SystemKey,
    ): Boolean
}
