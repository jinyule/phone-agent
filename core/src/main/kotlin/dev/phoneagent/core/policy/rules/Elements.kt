package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement

/** A piece of visible text with its position: an element's name or an OCR line. */
internal data class Piece(
    val text: String,
    val bounds: Bounds,
)

/** Kinds and text of elements within one snapshot. */
internal object Elements {
    fun byRef(
        screen: ScreenSnapshot,
        ref: ElementRef,
    ): UiElement? = ScreenIndex.of(screen).byRef(ref)

    fun editable(element: UiElement): Boolean =
        element.role == ElementRole.INPUT || ElementState.EDITABLE in element.states

    /** Takes a click: clickable and not disabled. */
    fun clickable(element: UiElement): Boolean =
        ElementState.CLICKABLE in element.states && ElementState.DISABLED !in element.states

    /** Takes a long click: long-clickable and not disabled. */
    fun longClickable(element: UiElement): Boolean =
        ElementState.LONG_CLICKABLE in element.states && ElementState.DISABLED !in element.states

    /** What the element says: its name, else the names in its own content ([content]) joined, else "". */
    fun label(
        element: UiElement,
        screen: ScreenSnapshot,
    ): String = element.name?.takeIf(String::isNotBlank) ?: content(element, screen).joinToString(" ")

    /**
     * The names inside [element] at any depth, in reading order: its descendants, except other
     * controls (and what is inside them) that do not cover its center, since activating [element]
     * does not activate those. Each element is visited once, so a cyclic tree ends.
     */
    fun content(
        element: UiElement,
        screen: ScreenSnapshot,
    ): List<String> = ScreenIndex.of(screen).content(element)

    /** Visible text on [screen]: element names and OCR lines. */
    fun pieces(screen: ScreenSnapshot): List<Piece> =
        screen.elements.mapNotNull { e -> e.name?.takeIf(String::isNotBlank)?.let { Piece(it, e.bounds) } } +
            screen.ocr.orEmpty().map { Piece(it.text, it.bounds) }

    /**
     * Texts around [target]: names of the other elements in its window (all elements when the
     * window is unknown) and the OCR lines.
     */
    fun context(
        target: UiElement,
        screen: ScreenSnapshot,
    ): List<String> =
        screen.elements
            .filter { around(it, target) }
            .mapNotNull { it.name?.takeIf(String::isNotBlank) } + screen.ocr.orEmpty().map { it.text }

    /**
     * The element of [after] that pairs with [element] of [before], another screen of the same
     * display, as the screen port pairs elements by identity (phase1 §3.3), less the context its
     * ref also depends on: alike are those of the same window, role, resource id, name, hint,
     * secrecy and label ([label]: what an unnamed row or control says through its content). When
     * [element] is the only one alike on [before]: the only one alike on [after] with its bounds,
     * else the only one alike. When it is not: only the one alike on [after] with its bounds, and
     * only when it is the only one with them on either screen. `null` otherwise: an element that
     * cannot be told for sure from another is not paired.
     */
    fun paired(
        element: UiElement,
        before: ScreenSnapshot,
        after: ScreenSnapshot,
    ): UiElement? {
        val label = label(element, before)
        val alike = { screen: ScreenSnapshot ->
            screen.elements.filter {
                it.window == element.window && it.role == element.role && it.resourceId == element.resourceId &&
                    it.name == element.name && it.hint == element.hint && it.secret == element.secret &&
                    label(it, screen) == label
            }
        }
        val placed = { other: UiElement -> other.bounds == element.bounds }
        val then = alike(before)
        val now = alike(after)
        val there = now.singleOrNull(placed)
        return if (then.size == 1) there ?: now.singleOrNull() else there?.takeIf { then.count(placed) == 1 }
    }

    /**
     * The port read [element]'s window in part ([ScreenSnapshot.partialWindows]; any window, when
     * the element's is not known): what is not on [screen] may still be in that window, so nothing
     * there may be taken for absent (policy-rules.md §0).
     */
    fun partlyRead(
        element: UiElement,
        screen: ScreenSnapshot,
    ): Boolean =
        if (element.window == null) screen.partialWindows.isNotEmpty() else element.window in screen.partialWindows

    /** [element] is another element in [target]'s window (any element when that window is unknown). */
    fun around(
        element: UiElement,
        target: UiElement,
    ): Boolean = element.ref != target.ref && (target.window == null || element.window == target.window)
}

/** Which element a touch reaches, as the actuator delivers taps. */
internal object Tree {
    /** How many ancestors a tap by ref climbs to find the control that takes the click (as the actuator does). */
    private const val MAX_ANCESTORS = 8

    /**
     * The control a tap by ref on [element] activates: [element] when it takes the click (the long
     * click when [long]), else the nearest of [MAX_ANCESTORS] ancestors that does and covers
     * [element]'s center; `null` when none does (the tap is then a gesture at the center).
     */
    fun clickTarget(
        element: UiElement,
        long: Boolean,
        screen: ScreenSnapshot,
    ): UiElement? {
        val center = Geometry.center(element.bounds)
        val takes = if (long) Elements::longClickable else Elements::clickable
        return (sequenceOf(element) + ScreenIndex.of(screen).ancestors(element))
            .take(MAX_ANCESTORS + 1)
            .firstOrNull { takes(it) && Geometry.contains(it.bounds, center.x, center.y) }
    }

    /**
     * What a touch that goes down at some cell of [region] may land on, smallest first: at each
     * cell, the elements there that take it and contain no other one there that does (the
     * innermost takes the touch); which of several unrelated ones is on top is not known. At a
     * cell where none does, the smallest element there. A short touch is taken by clickable
     * elements; a held one ([long]) also by long-clickable ones, and a clickable one that takes it
     * clicks when it is let go.
     */
    fun under(
        screen: ScreenSnapshot,
        region: Bounds,
        long: Boolean,
    ): List<UiElement> = landings(screen, region, long).landings.map(Landing::element)

    /**
     * As [under], with the cells of [region] where the touch lands on each element, and those
     * where there is no element ([Under]).
     */
    fun landings(
        screen: ScreenSnapshot,
        region: Bounds,
        long: Boolean,
    ): Under = ScreenIndex.of(screen).under(region, long)

    /** Whether some ancestor of [element] takes clicks: it is part of a control. */
    fun inControl(
        element: UiElement,
        screen: ScreenSnapshot,
    ): Boolean = ScreenIndex.of(screen).inControl(element)

    /**
     * [element] takes a click or a long click, or some ancestor does: it is a control or part of
     * one, whichever press activates it.
     */
    fun ofControl(
        element: UiElement,
        screen: ScreenSnapshot,
    ): Boolean {
        val index = ScreenIndex.of(screen)
        return Elements.clickable(element) || Elements.longClickable(element) || index.inControl(element) ||
            index.inHeldControl(element)
    }
}
