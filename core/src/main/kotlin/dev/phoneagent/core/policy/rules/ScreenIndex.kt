package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import java.util.BitSet
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * A value computed from a snapshot, kept for the last snapshot asked for (the same object, not an
 * equal one), so the lexicon, the resolver and the engine reading one snapshot compute it once.
 * [compute] must be a pure function of the snapshot; threads that race compute the same value.
 */
internal class PerScreen<T : Any>(
    private val compute: (ScreenSnapshot) -> T,
) {
    @Volatile
    private var last: Pair<ScreenSnapshot, T>? = null

    fun of(screen: ScreenSnapshot): T {
        val cached = last
        return if (cached != null && cached.first === screen) {
            cached.second
        } else {
            compute(screen).also { last = screen to it }
        }
    }
}

/**
 * The tree of one snapshot, indexed once (policy-rules.md §8): elements by ref, each one's parent
 * and children, whether some ancestor takes clicks or long clicks, how deep the tree is and how
 * much text it holds. Built in time and space in proportion to the snapshot; immutable but for the content of
 * elements, read once each ([content]) and only ever set to the one value it has.
 */
internal class ScreenIndex private constructor(
    screen: ScreenSnapshot,
) {
    private val elements = screen.elements
    private val positions: Map<ElementRef, Int> = elements.withIndex().associate { (i, e) -> e.ref to i }
    private val parents = IntArray(elements.size) { position(elements[it].parent) }
    private val children: Map<ElementRef?, List<Int>> = elements.indices.groupBy { elements[it].parent }
    private val controlled = BooleanArray(elements.size)
    private val held = BooleanArray(elements.size)
    private val contents = AtomicReferenceArray<List<String>>(elements.size)
    private val depths = IntArray(elements.size) { UNKNOWN }

    /** The longest chain of parents (0 when every element is at the top); [Int.MAX_VALUE] when parents form a cycle. */
    val depth: Int = ancestry()

    /** Positions of the elements, deepest first: each after every element below it (when [depth] is finite). */
    private val deepestFirst: IntArray = elements.indices.sortedByDescending { depths[it] }.toIntArray()

    /** Characters of all text on the screen: names, values, hints, resource ids and OCR lines. */
    val textLength: Long =
        elements.sumOf { e -> listOfNotNull(e.name, e.value, e.hint, e.resourceId).sumOf { it.length.toLong() } } +
            screen.ocr.orEmpty().sumOf { it.text.length.toLong() }

    /** The editable elements, in reading order. */
    val editables: List<UiElement> = elements.filter(Elements::editable)

    /** Positions of the elements by area, smallest first, in reading order among equals. */
    private val byArea: IntArray = elements.indices.sortedBy { Geometry.area(elements[it].bounds) }.toIntArray()

    fun byRef(ref: ElementRef): UiElement? = positions[ref]?.let(elements::get)

    /** The elements whose parent is [element], in reading order. */
    fun children(element: UiElement): List<UiElement> = children[element.ref].orEmpty().map(elements::get)

    /** Whether some ancestor of [element] takes clicks (meaningful when [depth] is finite). */
    fun inControl(element: UiElement): Boolean {
        val parent = position(element.parent)
        return parent >= 0 && (Elements.clickable(elements[parent]) || controlled[parent])
    }

    /** Whether some ancestor of [element] takes long clicks (meaningful when [depth] is finite). */
    fun inHeldControl(element: UiElement): Boolean {
        val parent = position(element.parent)
        return parent >= 0 && (Elements.longClickable(elements[parent]) || held[parent])
    }

    /** [element]'s ancestors, nearest first, computed as they are asked for; a cycle ends after every element. */
    fun ancestors(element: UiElement): Sequence<UiElement> =
        generateSequence(position(element.parent).takeIf { it >= 0 }) { at -> parents[at].takeIf { it >= 0 } }
            .take(elements.size)
            .map(elements::get)

    /**
     * As [Elements.content]: the names inside [element] at any depth in reading order, leaving out
     * other controls that do not cover its center and what is inside them. Read once for each
     * element of the snapshot; [element] may also be one that is not in it.
     */
    fun content(element: UiElement): List<String> {
        val at = positions[element.ref]
        if (at == null || elements[at] !== element) return contentOf(element)
        return contents.get(at) ?: contentOf(element).also { contents.set(at, it) }
    }

    /** Visits each element below [element] at most once ([Work.content]). */
    private fun contentOf(element: UiElement): List<String> {
        val center = Geometry.center(element.bounds)
        val seen = mutableSetOf(element.ref)
        val inside = mutableListOf<Int>()
        val queue = ArrayDeque(listOf(element.ref))
        while (queue.isNotEmpty()) {
            val below = children[queue.removeFirst()].orEmpty()
            Work.content.add(below.size.toLong())
            for (at in below) {
                val child = elements[at]
                val separate = Elements.clickable(child) && !Geometry.contains(child.bounds, center.x, center.y)
                if (!separate && seen.add(child.ref)) {
                    queue.addLast(child.ref)
                    inside += at
                }
            }
        }
        return inside.sorted().mapNotNull { elements[it].name?.takeIf(String::isNotBlank) }
    }

    /**
     * As [Tree.landings]: where a touch at some cell of [region] may land, smallest first. At each
     * cell, the elements there that take the touch (clickable, or also long-clickable when [long])
     * and have none below them there that does; at a cell where none does, the smallest element
     * there; at a cell without any element, nothing. Makes [PASSES] passes over the snapshot, each
     * looking at an element once, so it looks at most `PASSES · n` times at an element of a
     * snapshot of `n` ([Work.under]); each look handles the element's cells of [region] at once, in
     * time in proportion to the region's cells, which [Cells] bounds (meaningful when [depth] is
     * finite).
     */
    fun under(
        region: Bounds,
        long: Boolean,
    ): Under {
        val cells = Cells(region)
        val there = Array(elements.size) { cells.of(elements[it].bounds) }
        val takers =
            Array(elements.size) { at ->
                val element = elements[at]
                there[at]?.takeIf { Elements.clickable(element) || (long && Elements.longClickable(element)) }
            }
        // The cells where something below each element takes the touch, from the deepest up.
        val below = arrayOfNulls<BitSet>(elements.size)
        for (at in deepestFirst) {
            val parent = parents[at]
            val up = union(below[at], takers[at])
            if (parent >= 0 && up != null) below[parent] = union(below[parent], up)
        }
        val free = cells.all()
        for (taken in takers) {
            taken?.let(free::andNot)
        }
        val landings = mutableListOf<Landing>()
        for (at in byArea) {
            val own = takers[at]
            val landed = if (own == null) there[at]?.let { both(it, free) } else minus(own, below[at])
            if (landed != null && !landed.isEmpty) {
                landings += Landing(elements[at], landed)
                if (own == null) free.andNot(landed)
            }
        }
        Work.touches.increment()
        Work.under.add(PASSES * elements.size)
        return Under(landings, free)
    }

    private fun position(ref: ElementRef?): Int = ref?.let(positions::get) ?: -1

    /**
     * Fills [controlled] and [held] from the top down and returns the longest chain of parents, or
     * [Int.MAX_VALUE] as soon as a walk up the parents comes back to itself. Each element is on
     * one walk only.
     */
    private fun ancestry(): Int {
        var deepest = 0
        for (start in elements.indices) {
            val path = mutableListOf<Int>()
            var at = start
            while (at >= 0 && depths[at] == UNKNOWN) {
                depths[at] = ON_PATH
                path += at
                at = parents[at]
            }
            if (at >= 0 && depths[at] == ON_PATH) return Int.MAX_VALUE
            for (node in path.asReversed()) {
                val parent = parents[node]
                depths[node] = if (parent < 0) 0 else depths[parent] + 1
                controlled[node] = parent >= 0 && (Elements.clickable(elements[parent]) || controlled[parent])
                held[node] = parent >= 0 && (Elements.longClickable(elements[parent]) || held[parent])
                deepest = maxOf(deepest, depths[node])
            }
        }
        return deepest
    }

    /** Constants and the shared index. */
    companion object {
        private const val UNKNOWN = -2
        private const val ON_PATH = -1

        /**
         * Passes of [under] over the snapshot: each element's cells there, whether it takes the
         * touch, the cells below it that do, the cells where none does, and in area order what lands.
         */
        private const val PASSES = 5L
        private val LAST = PerScreen(::ScreenIndex)

        /** The index of [screen], built once for the last snapshot asked for. */
        fun of(screen: ScreenSnapshot): ScreenIndex = LAST.of(screen)
    }
}

/** The cells of [a] and of [b], `null` when neither has any; [a] or [b] itself when the other is `null`. */
private fun union(
    a: BitSet?,
    b: BitSet?,
): BitSet? =
    when {
        a == null -> {
            b
        }

        b == null -> {
            a
        }

        else -> {
            BitSet().apply {
                or(a)
                or(b)
            }
        }
    }

/**
 * Where a touch at some cell of a region may land ([ScreenIndex.under]), each set of cells a bit
 * per cell of the region as [Cells] numbers them.
 *
 * @property landings each element the touch may land on with the cells where it does, smallest
 *   first; unrelated elements that take the touch may share a cell.
 * @property bare the cells without any element, where the touch lands on nothing.
 */
internal class Under(
    val landings: List<Landing>,
    val bare: BitSet,
)

/** An element a touch may land on, and the cells of the region where it does ([Under]). */
internal class Landing(
    val element: UiElement,
    val cells: BitSet,
)
