package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.PressRules
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchSurface
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.ports.UiElement

/** What an action is aimed at once its target was resolved against a fresh read. */
internal sealed interface Aim {
    /**
     * An element of the fresh read, found again for the element it was [planned] on and, when the
     * policy allowed the action on another screen, for that screen's element of the same ref
     * ([judged]; `null`: the policy judged the planned screen, or none).
     */
    class AtElement(
        val element: ReadElement,
        val planned: Planned,
        val judged: Planned? = null,
    ) : Aim {
        /** The screens a press on [element] must agree with: [planned], and [judged] when there is one. */
        val plans: List<Planned> get() = listOfNotNull(planned, judged)
    }

    /**
     * A pixel, the one [point] (0–999) gives ([DisplayGeometry.toPixel]). A touch there that may
     * be one of [presses] (a tap, a swipe that presses where it starts) must reach what each of
     * [screens] shows at [point], as each of them ([PointCheck]); for other actions both are empty.
     */
    class AtPixel(
        val pixel: PixelPoint,
        val point: Target.Point,
        val screens: List<Seen>,
        val presses: Set<Press> = emptySet(),
    ) : Aim {
        /** The touches to check, one for each of [presses]. */
        val touches: List<Touch> get() = presses.map { Touch(point, pixel, it == Press.LONG) }
    }

    /** No explicit target: the focused field, the main list, the whole display. */
    data object Anywhere : Aim
}

/**
 * The element [ref] of the snapshot [on] an action was planned on, that snapshot as a gesture at
 * the center of [element] is checked against the fresh read ([seen]: the elements it shows, and
 * for each element of the fresh read, the ref of its element that one is,
 * [RefMatcher.Match.Found.carried]).
 */
internal class Planned(
    val on: SnapshotId,
    val ref: ElementRef,
    val seen: Seen,
) {
    /** The elements the snapshot shows. */
    val elements: List<UiElement> get() = seen.elements

    /** For each element of the fresh read, the ref of the snapshot's element it is, or `null`. */
    val carried: List<ElementRef?> get() = seen.carried

    /** The element [ref] as the planned snapshot shows it. */
    val element: UiElement get() = elements.first { it.ref == ref }
}

/**
 * The screen the policy allowed an action on (`ScreenPort.act`'s `judged`) as this port remembers
 * it, next to the one the action was planned on.
 */
internal sealed interface JudgedScreen {
    /** The policy judged the planned screen, which the port remembers, or none: only the planned one is checked. */
    data object AsPlanned : JudgedScreen

    /**
     * The port has forgotten it, the planned one or another: an action by ref is stale
     * (FORGOTTEN), and so is a touch at a point that may press, and a swipe ([Aims.resolve]).
     */
    data object Forgotten : JudgedScreen

    /** It judged [observed], another screen than the planned one. */
    class Other(
        val observed: Observed,
    ) : JudgedScreen

    /** How to tell them. */
    companion object {
        /** [judged] for an action planned on [on], looked up in [history]. */
        fun of(
            on: SnapshotId?,
            judged: SnapshotId?,
            history: SnapshotHistory,
        ): JudgedScreen =
            when {
                judged == null -> AsPlanned
                else -> history.get(judged)?.let { if (judged == on) AsPlanned else Other(it) } ?: Forgotten
            }
    }
}

/**
 * The screens an action names: the snapshot it was planned [on] ([planned] while this port
 * remembers it, else `null`) and the one the policy [judged] it on.
 */
internal class NamedScreens(
    val on: SnapshotId?,
    val planned: Observed?,
    val judged: JudgedScreen,
) {
    /**
     * Those of these screens the port remembers, the planned one first, each paired with [read] as
     * a ref would be found ([RefCarrier.pair]), and, when asked for ([Seen.loose]), with windows
     * told without digits, to check a touch at a point against ([PointCheck]).
     */
    fun seen(read: TreeRead): List<Seen> =
        listOfNotNull(planned, (judged as? JudgedScreen.Other)?.observed).map { screen ->
            val paired = RefCarrier.pair(screen.tree, read.nodes)
            Seen.of(screen, RefCarrier.refsOf(screen.tree, read.nodes, paired)) {
                RefCarrier.refsOf(
                    screen.tree,
                    read.nodes,
                    RefCarrier.pair(screen.tree, read.nodes, withoutDigits = true),
                )
            }
        }

    /**
     * Every press [swipe] may make where it starts, as the port's press rules tell
     * ([PortParts.press], [PressRules.presses]), on these screens the port remembers or on
     * [baseline]'s read (shown at its detail, on a display of [geometry] and of the port's kind):
     * on each, what takes a touch going down at its start there is what it went down on
     * ([PointCheck.takers]), in every cell the touch may go down in, as the policy finds them. On
     * a screen the port remembers, those are the cells by the touch it says
     * ([ScreenPixels.region]; [PortParts.unknownReachCells] either way of the start when it says
     * none); on the read, those by the display's size ([DisplayGeometry.reach]), the one the touch
     * is made at among them. The policy judged it on one of these screens; the read is where it is
     * made.
     */
    fun presses(
        swipe: UiAction.Swipe,
        parts: PortParts,
        baseline: Baseline,
        geometry: DisplayGeometry,
    ): Set<Press> {
        val start = swipe.from
        val remembered =
            listOfNotNull(planned?.snapshot, (judged as? JudgedScreen.Other)?.observed?.snapshot).map { screen ->
                val cells = ScreenPixels.region(start.x, start.y, screen.touch, parts.unknownReachCells)
                Pressable(screen.elements, screen.touch, screen.surface.kind, cells)
            }
        val shown = baseline.read.provisional(baseline.detail)
        val read = Pressable(shown, geometry.touch, parts.surface.kind, geometry.reach(start))
        return (remembered + read).flatMapTo(LinkedHashSet()) { screen ->
            parts.press.presses(swipe, screen.touch, screen.kind) { press ->
                PointCheck.takers(screen.elements, screen.cells, press == Press.LONG)
            }
        }
    }
}

/**
 * The [elements] of a screen read from a display of [kind] that takes touches as [touch] says,
 * with the [cells] a touch at a swipe's start may go down in there.
 */
private class Pressable(
    val elements: List<UiElement>,
    val touch: TouchSurface?,
    val kind: SurfaceKind,
    val cells: Bounds,
)

/** Result of [Aims.resolve]. */
internal sealed interface Resolution {
    /** The target is usable. */
    class Aimed(
        val aim: Aim,
    ) : Resolution

    /** The planned element no longer matches ([reason]): the model must observe again. */
    data class Stale(
        val reason: StaleReason,
    ) : Resolution

    /** The target is invalid; [reason] is for the model, in English. */
    data class Invalid(
        val reason: String,
    ) : Resolution
}

/** Resolves targets and finds fields and containers in a fresh read. */
internal object Aims {
    private const val MAX_ANCESTORS = 8
    private const val MAX_DESCENDANTS = 300

    /**
     * Resolves the target of [action] ([targetOf]) against [read]. A ref is found on the snapshot
     * the action was planned on ([NamedScreens.on]), and, when the policy judged another screen
     * ([NamedScreens.judged]), on that one too, which must give it to the same element of [read]
     * ([alsoJudged]). A point a touch that may be one of [presses] is aimed at (a tap, a swipe that
     * presses where it starts) carries those screens, to be checked before the touch
     * ([PointCheck]); either one forgotten makes it stale (FORGOTTEN). So does the screen the
     * policy judged a swipe on, forgotten, when the swipe presses on none of the screens the port
     * remembers nor on [read]: whether it pressed on the forgotten one cannot be told, and the
     * policy may have judged it a press there. A swipe the policy judged on no screen, or on one
     * the port remembers, is made as a swipe when it presses on none.
     */
    fun resolve(
        action: UiAction,
        presses: Set<Press>,
        screens: NamedScreens,
        read: TreeRead,
        geometry: DisplayGeometry,
    ): Resolution =
        when (val target = targetOf(action)) {
            null -> {
                Resolution.Aimed(Aim.Anywhere)
            }

            is Target.Point -> {
                val pixel = geometry.toPixel(target)
                val forgotten =
                    (screens.on != null && screens.planned == null) || screens.judged == JudgedScreen.Forgotten
                when {
                    (forgotten && presses.isNotEmpty()) ||
                        (action is UiAction.Swipe && screens.judged == JudgedScreen.Forgotten) -> {
                        Resolution.Stale(StaleReason.FORGOTTEN)
                    }

                    presses.isEmpty() -> {
                        Resolution.Aimed(Aim.AtPixel(pixel, target, emptyList()))
                    }

                    else -> {
                        Resolution.Aimed(
                            Aim.AtPixel(pixel, target, screens.seen(read), presses),
                        )
                    }
                }
            }

            is Target.Ref -> {
                resolveRef(target, screens, read)
            }
        }

    private fun resolveRef(
        target: Target.Ref,
        screens: NamedScreens,
        read: TreeRead,
    ): Resolution {
        val on = screens.on
        val planned = screens.planned
        val judged = screens.judged
        return when {
            on == null -> {
                Resolution.Invalid("element @${target.ref} needs the screen id it came from")
            }

            planned == null || judged == JudgedScreen.Forgotten -> {
                Resolution.Stale(StaleReason.FORGOTTEN)
            }

            else -> {
                when (val match = RefMatcher.match(planned, target.ref, read)) {
                    is RefMatcher.Match.Found -> {
                        val shown = Planned(on, target.ref, Seen.of(planned, match.carried))
                        alsoJudged(match.element, shown, judged, read)
                    }

                    is RefMatcher.Match.Stale -> {
                        Resolution.Stale(match.reason)
                    }

                    RefMatcher.Match.UnknownRef -> {
                        Resolution.Invalid("screen $on has no element @${target.ref}")
                    }
                }
            }
        }
    }

    /**
     * [element] of [read], found for the ref of [planned], when the screen the policy [judged]
     * gives that ref to the same element of [read]; else stale: as [RefMatcher] finds it there
     * (the element is gone, moved, replaced or ambiguous there), NOT_FOUND when that screen did not
     * show the ref, MOVED when it gives the ref to another element.
     */
    private fun alsoJudged(
        element: ReadElement,
        planned: Planned,
        judged: JudgedScreen,
        read: TreeRead,
    ): Resolution {
        if (judged !is JudgedScreen.Other) return Resolution.Aimed(Aim.AtElement(element, planned))
        val screen = judged.observed.snapshot
        return when (val match = RefMatcher.match(judged.observed, planned.ref, read)) {
            is RefMatcher.Match.Found -> {
                if (match.element === element) {
                    val shown = Planned(screen.id, planned.ref, Seen.of(judged.observed, match.carried))
                    Resolution.Aimed(Aim.AtElement(element, planned, shown))
                } else {
                    Resolution.Stale(StaleReason.MOVED)
                }
            }

            is RefMatcher.Match.Stale -> {
                Resolution.Stale(match.reason)
            }

            RefMatcher.Match.UnknownRef -> {
                Resolution.Stale(StaleReason.NOT_FOUND)
            }
        }
    }

    /**
     * Whether [aim] is on [ownPackage]'s UI in [read]. Actions without a target are checked by what
     * they act on (ActionRun: BACK, HOME and a scroll of the main list by the window in front,
     * ENTER and typing by the field's package; Actuator: every gesture at its start point).
     */
    fun onOwnUi(
        aim: Aim,
        read: TreeRead,
        ownPackage: String,
    ): Boolean =
        when (aim) {
            is Aim.AtElement -> aim.element.windowPackage == ownPackage
            is Aim.AtPixel -> ownAt(read, aim.pixel, ownPackage)
            Aim.Anywhere -> false
        }

    /**
     * Whether a touch at [pixel] may reach a window of [ownPackage] in [read]: the window it goes
     * to, or one above it whose place is not known ([TouchWindows.at]), among every window a touch
     * may land on, the status and navigation bars, the keyboard and overlays included.
     */
    fun ownAt(
        read: TreeRead,
        pixel: PixelPoint,
        ownPackage: String,
    ): Boolean = TouchWindows.at(read.touchWindows, pixel).any { it.pkg == ownPackage }

    /** [node] itself when editable, else its first editable descendant. */
    fun editableIn(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(node) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < MAX_DESCENDANTS) {
            val next = queue.removeFirst()
            if (next.isEditable) return next
            for (i in 0 until next.childCount) next.getChild(i)?.let(queue::add)
        }
        return null
    }

    /** The smallest text field of [read] containing [pixel]. */
    fun editableAt(
        read: TreeRead,
        pixel: PixelPoint,
    ): ReadElement? =
        read.elements
            .filter { it.element.role == ElementRole.INPUT && it.pixels.contains(pixel.x.toInt(), pixel.y.toInt()) }
            .minByOrNull { it.pixels.width().toLong() * it.pixels.height() }

    /** The editable node holding input focus in [windows], looking inside focused containers (WebViews). */
    fun focusedEditable(windows: List<AccessibilityWindowInfo>): AccessibilityNodeInfo? =
        ScreenReader
            .contentWindows(windows)
            .asSequence()
            .mapNotNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }
            .firstNotNullOfOrNull { focused ->
                if (focused.isEditable) focused else editableIn(focused)?.takeIf { it.isFocused }
            }

    /** The nearest scrollable node at or above [element], with its bounds. */
    fun scrollableAround(
        element: ReadElement,
        geometry: DisplayGeometry,
    ): NodeTarget? {
        val node =
            generateSequence(element.node) { it.parent }
                .take(MAX_ANCESTORS + 1)
                .firstOrNull { it.isScrollable }
        return node?.let { found ->
            geometry.clip(Rect().also(found::getBoundsInScreen))?.let { NodeTarget(found, it) }
        }
    }

    /** The smallest scrollable element containing [pixel]. */
    fun scrollableAt(
        read: TreeRead,
        pixel: PixelPoint,
    ): ReadElement? =
        read.elements
            .filter { it.node.isScrollable && it.pixels.contains(pixel.x.toInt(), pixel.y.toInt()) }
            .minByOrNull { it.pixels.width().toLong() * it.pixels.height() }

    /** The largest scrollable element outside [ownPackage]'s windows: the screen's main list. */
    fun mainScrollable(
        read: TreeRead,
        ownPackage: String,
    ): ReadElement? =
        read.elements
            .filter { it.node.isScrollable && it.windowPackage != ownPackage }
            .maxByOrNull { it.pixels.width().toLong() * it.pixels.height() }
}

/** What [action] is aimed at: its target, a swipe's start, or `null` for none. */
internal fun targetOf(action: UiAction): Target? =
    when (action) {
        is UiAction.Tap -> action.target
        is UiAction.Type -> action.target
        is UiAction.Scroll -> action.target
        is UiAction.Swipe -> action.from
        is UiAction.SetWheel -> action.target
        is UiAction.Key -> null
    }
