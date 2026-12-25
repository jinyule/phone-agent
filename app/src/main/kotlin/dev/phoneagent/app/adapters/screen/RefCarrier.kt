package dev.phoneagent.app.adapters.screen

import android.view.accessibility.AccessibilityNodeInfo
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef

/**
 * One node of a screen the port showed, as [RefCarrier] remembers it: every node the read walked
 * ([TreeRead.nodes]), whatever the detail shown. [ref] is the element's ref, `null` for a node the
 * read left out; [parent] is the index in the tree of the node above; [held] is the node itself
 * where the read held on to it ([ReadNode.held]), `null` for every other node.
 */
internal class TreeEntry(
    val ref: ElementRef?,
    val identity: ElementIdentity,
    val bounds: Bounds?,
    val parent: Int?,
    val held: HeldNode? = null,
)

/**
 * Keeps refs stable from one screen to the next, so the model can keep using `@e12` and a diff that
 * pairs screens by ref shows only what changed: a ref that appears in both screens names the same
 * element. [RefMatcher] pairs a planned screen with a fresh read the same way.
 *
 * An element keeps its ref when the port can tell it is the same element: same [ElementIdentity]
 * (window, role, view id, name, its context: every label of its window outside lists, or every
 * label of its row) under the same parent, and that combination occurs exactly once in each
 * screen; among several, only the one at the same place in both screens keeps its ref; among
 * several at that same place too, only a bare container ([HeldNode.twin]) that the system says is
 * the same node in both screens is told (below). Parents
 * are paired first, so an element whose parent got a new ref gets one too. Anything ambiguous,
 * and any element whose identity is not [ElementIdentity.reliable] (read only in part, or a row
 * the list's edge cut down to its controls, it or a node above it), gets a new number above all
 * numbers handed out before, and its old ref is void: a ref never comes back for a different
 * element.
 *
 * The nodes a read leaves out (out of view, too small, alike to a kept node) are paired with the
 * rest by the same rules, as were they kept, by their place in the tree; they take no ref and no
 * number. So an element below them keeps its ref only below the very nodes it
 * was below: one that comes in below another node alike, at the same place, gets a new ref. An
 * element keeps a ref only from an element: one that was left out and is kept now gets a new one.
 *
 * Layers of one box alike in all of this (Chrome's page and the surface under it, each in a
 * container without a label) are told by the node itself, never by their order or by what they
 * hold: another tab showing the same page holds the same and is another node. The nodes are
 * compared by `AccessibilityNodeInfo.equals`, which from API 30 to 36 is true for the same source
 * node id and the same window id, and for nothing else. The source node id is the view's
 * accessibility id, which its process never hands out twice, with the id of the virtual node the
 * view's app gives (a web page, a Compose tree). A view of a process started anew may have the
 * id of an old one; its window has another id. Only a container on the display that has no label
 * and does not react to the user is told so; other layers are numbered anew. The container may
 * stay and hold something else (a tab that went to another page, or loaded the same one again, and
 * shows the same), so directly below it a node keeps its ref only when it is the same node too.
 *
 * It renumbers rather than guess: any changed label outside lists (a clock, a carousel, a banner)
 * gives everything of that window outside lists new refs, the lists and their rows with it; any
 * changed text of a row (a counter, a countdown) gives that row new refs.
 *
 * What this cannot tell apart (phase1 §3.3 "已知缺口"):
 * - a row replaced by one holding the very same labels (rows without text of their own, a pager
 *   of photos described alike);
 * - elements alike within one context (same role, view id and name: two plain "+" buttons of one
 *   row) are told apart only by their place, so two that swap places swap refs;
 * - in a list whose rows have no node of their own, rows are split at the controls, and a
 *   control's part holds the text after the control before it, up to it. Where that text cannot
 *   tell which item it belongs to (only the control's own label, or only generic text such as a
 *   count or a price), the control is told apart by that text and its place only: when the row
 *   before is replaced or removed and another control alike comes to its place, that one takes
 *   the ref. Shapes measured: a control before its text (a checkbox, then its label: it is taken
 *   with the text before it); a text wrapped alone in a layout that takes no clicks (the layout is
 *   a row by itself); the second control of an item and those after it (share after like); and
 *   controls with generic text between them (a quantity stepper);
 * - nodes told by the node itself, as above, in a tree of virtual nodes whose app numbers them by
 *   their place rather than by what they are: they are told by that place;
 * - a page in a container that nothing else is like (a WebView alone in its app's screen): the
 *   container is told without the node, and a page that shows the same as the one before it, at
 *   another address too, keeps its refs;
 * - what comes into a document of a browser that stays (a single-page app that goes to another
 *   route, a frame that loads another page): the document's root is the same node, and what is
 *   below it is told without the node, so what shows the same labels at the same bounds keeps its
 *   refs. In Chrome too: its containers are told by the node, which looks no further than the root;
 * - a row the list's edge cut where the text left still tells nothing apart: rule 4 catches only
 *   rows cut down to their controls (Compose may take clipped nodes out of the tree).
 *
 * Refs live on every visible node, so switching between BRIEF and FULL keeps them.
 */
internal object RefCarrier {
    /**
     * The [refs] of a read, one per element, the [tree] to remember for the next read, and
     * [lastUsed], the highest number handed out so far.
     */
    class Carried(
        val refs: List<ElementRef>,
        val tree: List<TreeEntry>,
        val lastUsed: Int,
    )

    private const val PREFIX = "e"

    /** No node of the previous screen: what [pair] gives a fresh node it cannot pair. */
    const val NONE: Int = -1

    /** A fresh node whose parent was paired with no node of the previous screen: no old node has it as parent. */
    private data class Unpaired(
        val index: Int,
    )

    private data class Loose(
        val identity: ElementIdentity,
        val parent: Any?,
    )

    private data class Exact(
        val loose: Loose,
        val bounds: Bounds?,
    )

    /** The nodes two reads held on to, matched by the node itself. */
    private class HeldNodes(
        previous: List<TreeEntry>,
        private val fresh: List<ReadNode>,
    ) {
        private val old = previous.indices.groupBy { previous[it].held?.node }
        private val new = fresh.groupingBy { it.held?.node }.eachCount()

        /** The old node that fresh node [i] is, there once among the nodes held of each read. */
        fun same(i: Int): Int? = fresh[i].held?.node?.let { sole(old[it], new[it]) }
    }

    /**
     * Refs for the elements of [fresh] (the nodes of one read, [TreeRead.nodes]) carried from
     * [previous], the tree of the last screen of this port (`null` for the first). [lastUsed] is
     * the highest number handed out before; new refs are numbered in reading order.
     */
    fun carry(
        previous: List<TreeEntry>?,
        fresh: List<ReadNode>,
        lastUsed: Int,
    ): Carried {
        val old = previous.orEmpty()
        val carried = refsOf(old, fresh, pair(old, fresh))
        var next = maxOf(lastUsed, old.maxOfOrNull(::numberOf) ?: 0)
        val refs = carried.map { it ?: ElementRef("$PREFIX${++next}") }
        val tree = fresh.map { TreeEntry(it.element?.let(refs::get), it.identity, it.bounds, it.parent, it.held) }
        return Carried(refs, tree, next)
    }

    /**
     * For each element of [fresh], the ref of the element of [previous] it is by [paired] (as
     * [pair] gives it), or `null`: paired with nothing, or with a node that was left out.
     */
    fun refsOf(
        previous: List<TreeEntry>,
        fresh: List<ReadNode>,
        paired: IntArray,
    ): List<ElementRef?> =
        fresh.indices.filter { fresh[it].element != null }.map { previous.getOrNull(paired[it])?.ref }

    /**
     * For each node of [fresh] (parents before children), the index in [previous] of the node it
     * is, or [NONE] when it cannot tell. With [withoutDigits], identities are compared with the
     * contexts of windows told without digits ([ElementIdentity.withoutDigits]): only to find what a
     * touch reaches past a clock that ticked ([NamedScreens.seen]), never to carry a ref.
     */
    fun pair(
        previous: List<TreeEntry>,
        fresh: List<ReadNode>,
        withoutDigits: Boolean = false,
    ): IntArray {
        val identity = { told: ElementIdentity -> if (withoutDigits) told.withoutDigits() else told }
        val trusted = previous.indices.filter { previous[it].identity.reliable }
        val oldIdentities = trusted.associateWith { identity(previous[it].identity) }
        val looseOld = trusted.groupBy { Loose(oldIdentities.getValue(it), previous[it].parent) }
        val oldExact =
            trusted.associateWith {
                Exact(Loose(oldIdentities.getValue(it), previous[it].parent), previous[it].bounds)
            }
        val exactOld = trusted.groupBy(oldExact::getValue)
        val held = HeldNodes(previous, fresh)
        val paired = IntArray(fresh.size) { NONE }
        // The fresh containers told by the node itself.
        val byNode = BooleanArray(fresh.size)
        val looseOf = { i: Int ->
            Loose(
                identity(fresh[i].identity),
                fresh[i].parent?.let { parent ->
                    paired[parent].takeIf { it != NONE }
                        ?: Unpaired(parent)
                },
            )
        }
        for (level in fresh.indices
            .groupBy { fresh[it].depth }
            .toSortedMap()
            .values) {
            val loose = level.associateWith(looseOf)
            val exact = level.associateWith { Exact(loose.getValue(it), fresh[it].bounds) }
            val looseCount = loose.values.groupingBy { it }.eachCount()
            val exactCount = exact.values.groupingBy { it }.eachCount()
            for (i in level.filter { fresh[it].identity.reliable }) {
                val parent = fresh[i].parent
                val same = held.same(i)
                val alike =
                    sole(exactOld[exact.getValue(i)], exactCount[exact.getValue(i)])
                        ?: sole(looseOld[loose.getValue(i)], looseCount[loose.getValue(i)])
                if (alike == null) {
                    val twin = same?.takeIf { areTwins(previous[it], fresh[i]) && oldExact[it] == exact[i] }
                    byNode[i] = twin != null
                    paired[i] = twin ?: NONE
                }
                // What a container told by the node holds has to be the same node too.
                val stayed = parent == null || !byNode[parent] || same == alike
                if (alike != null && stayed) paired[i] = alike
            }
        }
        return paired
    }

    private fun areTwins(
        old: TreeEntry,
        new: ReadNode,
    ): Boolean = old.held?.twin == true && new.held?.twin == true

    /** The only old node, when it is also the only fresh one. */
    private fun sole(
        old: List<Int>?,
        freshCount: Int?,
    ): Int? = old?.singleOrNull()?.takeIf { freshCount == 1 }

    private fun numberOf(entry: TreeEntry): Int = entry.ref?.let { it.value.removePrefix(PREFIX).toIntOrNull() } ?: 0
}
