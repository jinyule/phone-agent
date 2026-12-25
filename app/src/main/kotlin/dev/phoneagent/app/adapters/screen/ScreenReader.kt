/*
 * Adapted from Mika, app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ScreenReader.kt
 * (https://github.com/wangzan101/Mika, commit 9cef3750addd20b2af9e3214a8f5e56301670174),
 * Copyright 2026 wangzan101, licensed under the Apache License, Version 2.0 (see NOTICE): the
 * skipped window types, contentWindows, topPackage and the depth limit.
 * Modified by PhoneAgent contributors: rewritten in English, merged into PhoneAgent's own classes.
 */
package dev.phoneagent.app.adapters.screen

import android.annotation.SuppressLint
import android.graphics.Rect
import android.graphics.Region
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ListRow
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.UiElement

/**
 * Where a node sits in a read: its window, the index of the nearest kept node above, its depth.
 *
 * @property windowId accessibility id of the node's window.
 * @property windowPackage package of the node's window, or `null` when unknown.
 * @property parent index in [TreeRead.elements] of the nearest node above it, or `null` at the top.
 * @property depth how many nodes of the read are above it.
 */
internal class NodePlace(
    val windowId: Int,
    val windowPackage: String?,
    val parent: Int?,
    val depth: Int,
)

/**
 * One visible node of a [TreeRead] with the live node it came from.
 *
 * @property element the node as the model would see it; [UiElement.ref] and [UiElement.parent]
 *   are provisional (`e<index + 1>` in this read) until [TreeRead.project] gives the port's refs.
 * @property target the node to act on (valid until the window changes) and its bounds in display
 *   pixels, clipped to the display.
 * @property place where it sits in the read.
 * @property brief whether [SnapshotDetail.BRIEF] shows it.
 * @property identity who it is, for carrying and re-matching refs.
 * @property whole the whole texts of its name and value where [element] has them cut, `null`
 *   when neither is.
 */
internal class ReadElement(
    val element: UiElement,
    val target: NodeTarget,
    val place: NodePlace,
    val brief: Boolean,
    val identity: ElementIdentity,
    val whole: WholeTexts? = null,
) {
    /** The node to act on. */
    val node: AccessibilityNodeInfo get() = target.node

    /** Its bounds in display pixels. */
    val pixels: Rect get() = target.pixels

    /** Package of its window, or `null` when unknown. */
    val windowPackage: String? get() = place.windowPackage

    /** Index of the nearest node above it, or `null` at the top. */
    val parent: Int? get() = place.parent

    /** How many nodes of the read are above it. */
    val depth: Int get() = place.depth
}

/**
 * The whole texts of an element's own label ([name]) and value ([value]) that its [UiElement]
 * has cut to [NodeText.MAX_TEXT], each `null` when not cut: what the port digests for the policy
 * ([TreeRead.cut]). Held in memory alone: never shown, logged or printed.
 */
internal class WholeTexts(
    val name: String?,
    val value: String?,
)

/**
 * A node visited during a read, including nodes left out because they are out of view, too
 * small, or duplicates of kept nodes. [RefCarrier] pairs them as it would pair them were they
 * kept, so that a descendant keeps its ref only under the same ancestor.
 *
 * @property identity the identity it has, or would have had kept ([Identities.of]).
 * @property bounds where it is, as a kept node's [UiElement.bounds]; `null` when off the display.
 * @property parent index in [TreeRead.nodes] of the node above it, or `null` for a window's root.
 * @property depth how many nodes are above it in its window.
 * @property element its index in [TreeRead.elements], or `null` when the read leaves it out.
 * @property held the node itself, where the read holds on to it ([HeldNode] says which); `null` for
 *   every other.
 */
internal class ReadNode(
    val identity: ElementIdentity,
    val bounds: Bounds?,
    val parent: Int?,
    val depth: Int,
    val element: Int?,
    val held: HeldNode? = null,
)

/**
 * A node a read holds on to because its identity, parent and bounds do not tell enough about it. It
 * outlives the read, to be compared with the nodes of later ones ([RefCarrier]). No node may be
 * recycled: before API 33 a recycled one is handed out again as another.
 *
 * @property twin whether the node is a container only it can tell: it is on the display
 *   ([ReadNode.bounds]), has no label, does not react to the user ([NodeFacts.interactive]), and
 *   another node of the read has the same identity, parent and bounds. If not, it is directly below
 *   such a container and tells what that one holds now.
 */
internal class HeldNode(
    val node: AccessibilityNodeInfo,
    val twin: Boolean,
)

/** The nodes of a read that leaves out none of its nodes: [elements] themselves. */
internal fun nodesOf(elements: List<ReadElement>): List<ReadNode> =
    elements.mapIndexed { i, kept -> ReadNode(kept.identity, kept.element.bounds, kept.parent, kept.depth, i) }

/**
 * What a read found about the windows of the display.
 *
 * @property packages package of each content window by window id (`null` when its root is
 *   unreadable), the status and navigation bars included.
 * @property top the top-most application windows ([TopWindows]).
 * @property front package of the window keys act on: the focused content window, else the
 *   top-most one (`null` when unknown).
 * @property bars ids of the status and navigation bar windows, which the read leaves out.
 * @property touch every window of the display a touch may land on, top-most first
 *   ([ScreenReader.touchWindows]): the soft keyboard and the other windows the read leaves out too.
 * @property partial ids of the content windows of the display some node of which the read did not
 *   walk: one deeper than [ScreenReader.MAX_DEPTH], one the node budget left unvisited, or a child
 *   that could not be read; and of the application windows (an app's own, its dialogs and pop-ups)
 *   whose root could not be read. Those hold no element, so for the policy they count only where
 *   no element places a send in a window (the snapshot's `partialWindows`: no sure draft field
 *   found, or the anchor's window not known): one of them may hold the draft. The other content
 *   windows whose root could not be read are left out, those accessibility reports as TYPE_SYSTEM:
 *   the system's (the notification shade, a heads-up notification, the volume panel, a system
 *   dialog) and apps' overlays, whoever's. What the port holds to is that with its root not read
 *   nothing in such a window can be pressed: no element to press by ref, a touch refused
 *   ([TouchWindow.tree]), and an enter or typing without a ref goes to a focused field read only.
 *   Where a draft is sent by a send button in its own window, as in an inline reply in the shade,
 *   that draft is not sent; that no control in another window sends a draft in an app's overlay is
 *   assumed, the window's type does not show it. That holds for a root not read only: a
 *   TYPE_SYSTEM window walked in part counts as any other, so with no sure draft field found it
 *   leaves a send unbound at every level, on the main display mostly
 *   (policy-rules.md §6.5). Telling those apart by type later may drop only that branch: a send
 *   whose anchor is in such a window is still unbound.
 *   Kept apart from [TouchWindow.tree]: a window walked in part was walked, and its elements the
 *   read did get are paired as any other's, and pressed by ref through the node action of the
 *   element that takes the press; no touch checked as a press ([PointCheck]) is made on it: a tap
 *   at a point, a swipe that presses where it starts, the touch at the center of a press by ref no
 *   element takes (a long press of a control that takes only clicks). A swipe that does not press,
 *   and the port's own swipe for a scroll, are made on it as on any window.
 */
internal class WindowFacts(
    val packages: Map<Int, String?>,
    val top: TopWindows,
    val front: String?,
    val bars: Set<Int>,
    val touch: List<TouchWindow>,
    val partial: Set<Int> = emptySet(),
)

/**
 * A window a touch may land on: its [id], the part of the display where it takes the touches
 * ([area], in pixels; empty when where it lies is not known, [located]), the package of its root
 * ([pkg], `null` when unreadable), whether it is the soft [keyboard], and whether the read walked
 * its [tree], so that what it holds is on the screen the policy judges: not for the windows the
 * read leaves out (the soft keyboard, accessibility overlays, the magnifier, the split-screen
 * divider, the status and navigation bars), for one whose root could not be read, nor for one
 * some node of which the node budget ([ScreenTimings.nodeBudget]) left unvisited, the budget having
 * run out in it or before it; one it just sufficed for was walked. A walked window may still lack
 * nodes cut at the depth limit or children that could not be read ([TreeRead.partial]).
 */
internal class TouchWindow(
    val id: Int,
    val area: Region,
    val keyboard: Boolean,
    val pkg: String?,
    val tree: Boolean,
) {
    /** Whether where it takes touches is known: a window with no area could be anywhere. */
    val located: Boolean get() = !area.isEmpty
}

/**
 * The top-most application windows of a read.
 *
 * @property readable id of the top-most application window with a readable package, or `null`:
 *   the window the read's package comes from.
 * @property app the top-most application window, `null` when there is none: what a launch is
 *   confirmed by.
 */
internal class TopWindows(
    val readable: Int?,
    val app: AppOnTop?,
)

/**
 * The top-most application window of a read, by its [pkg]: `null` when it cannot be read, and then
 * what is on top is unknown, not another app.
 */
internal class AppOnTop(
    val pkg: String?,
)

/**
 * The window trees of one display at one moment: every visible node, whatever the detail; a
 * snapshot shows a projection of it ([project]).
 *
 * @property elements visible nodes in reading order: top-most window first, then pre-order within a window.
 * @property pkg package of the top-most application window, or `null` when there is none.
 * @property keyboard a soft keyboard window is on the display.
 * @property windows what the read found about the windows.
 * @property nodes every node walked, kept or not, in the same order: what refs are paired by.
 */
internal class TreeRead(
    val elements: List<ReadElement>,
    val pkg: String?,
    val keyboard: Boolean,
    val windows: WindowFacts,
    val nodes: List<ReadNode> = nodesOf(elements),
) {
    /** Package of each content window by window id, bars included. */
    val windowPackages: Map<Int, String?> get() = windows.packages

    /** Id of the window [pkg] comes from, or `null` when there is none. */
    val topWindow: Int? get() = windows.top.readable

    /**
     * Package of the top-most application window, `null` when there is none or its package cannot
     * be read ([ScreenReader.topPackage], [TopWindows.app]).
     */
    val topApplication: String? get() = windows.top.app?.pkg

    /** Whether there is a top-most application window and its package cannot be read. */
    val topUnreadable: Boolean get() = windows.top.app.let { it != null && it.pkg == null }

    /** Package of the window keys act on (`null` when unknown). */
    val frontPackage: String? get() = windows.front

    /** Ids of the status and navigation bar windows, left out of the read. */
    val systemBars: Set<Int> get() = windows.bars

    /** Whether the display had no content window, bars aside: nothing for the read to walk. */
    val noWindow: Boolean get() = windows.packages.keys.all { it in windows.bars }

    /** Ids of the windows read in part ([WindowFacts.partial]). */
    val partial: Set<Int> get() = windows.partial

    /**
     * Every window a touch may land on, top-most first, the soft keyboard and this app's own
     * overlays included: what a touch reaches ([TouchWindows]) and whether it is this app's.
     */
    val touchWindows: List<TouchWindow> get() = windows.touch

    /**
     * The elements [detail] shows, with [refs] (one per element of the read) as their refs; each
     * parent is the nearest shown element above.
     */
    fun project(
        refs: List<ElementRef>,
        detail: SnapshotDetail,
    ): List<UiElement> {
        val shown = shown(detail)
        return elements.indices.filter { shown[it] }.map { i ->
            val above = generateSequence(elements[i].parent) { elements[it].parent }.firstOrNull { shown[it] }
            elements[i].element.copy(ref = refs[i], parent = above?.let(refs::get))
        }
    }

    /**
     * For each element [detail] shows whose name or value was cut ([ReadElement.whole]), by its
     * ref of [refs] (as [project] gives them), the [digest] of each whole text that was cut.
     */
    fun cut(
        refs: List<ElementRef>,
        detail: SnapshotDetail,
        digest: (String) -> String,
    ): Map<ElementRef, CutText> {
        val shown = shown(detail)
        return elements.indices
            .filter { shown[it] }
            .mapNotNull { i ->
                elements[i].whole?.let { refs[i] to CutText(it.name?.let(digest), it.value?.let(digest)) }
            }.toMap()
    }

    /**
     * For each element [detail] shows that is in a list, by its ref of [refs] (as [project] gives
     * them), in reading order, the lists it is in, outermost first, each with its row ([ListRow]):
     * walked nodes whose role is [ElementRole.LIST], shown or not, and their children it is in,
     * numbered by their index in [nodes].
     */
    fun lists(
        refs: List<ElementRef>,
        detail: SnapshotDetail,
    ): Map<ElementRef, List<ListRow>> {
        val shown = shown(detail)
        // In reading order, as the elements are: a log reads, and two logs compare, as the screen.
        val lists = LinkedHashMap<ElementRef, List<ListRow>>()
        nodes.forEachIndexed { at, node ->
            val element = node.element?.takeIf { shown[it] } ?: return@forEachIndexed
            val rows = ArrayList<ListRow>()
            var below = at
            var above = node.parent
            while (above != null) {
                if (nodes[above].identity.role == ElementRole.LIST) rows += ListRow(above, below)
                below = above
                above = nodes[above].parent
            }
            if (rows.isNotEmpty()) lists[refs[element]] = rows.asReversed()
        }
        return lists
    }

    /** Whether [detail] shows each element. */
    private fun shown(detail: SnapshotDetail): BooleanArray =
        BooleanArray(elements.size) { detail == SnapshotDetail.FULL || elements[it].brief }

    /** [project] with the provisional refs of this read. */
    fun provisional(detail: SnapshotDetail): List<UiElement> = project(elements.map { it.element.ref }, detail)
}

/**
 * Turns accessibility windows into [UiElement]s (see `docs/design/phase1-architecture.md` §3.3).
 * Stateless: each call walks the live trees again and keeps every visible node. [RefCarrier]
 * assigns refs.
 *
 * Shown in [SnapshotDetail.BRIEF]: visible nodes with a name or an interaction (clickable,
 * editable, scrollable, checkable, range), and unnamed leaf views covering at least
 * [OPAQUE_LEAF_SHARE] of the display (canvas, video, WebView without accessibility) so tree
 * quality can see them. [SnapshotDetail.FULL] shows every visible node.
 *
 * A node alike to a kept one above it is left out, as nested views often repeat one text in one
 * box: alike is the same window, role, name, value and bounds, and the same as to reacting to the
 * user at all, taking clicks, taking long clicks and being enabled.
 *
 * The status and navigation bars are left out ([isSystemBar]): their clock and icons change on
 * their own and would make every screen look changed. Other system windows (dialogs, heads-up
 * notifications, the notification shade, pickers) are kept, and so is every window of this app,
 * whatever its shape. Which window takes touches where is recorded for every window, those left
 * out included ([TreeRead.touchWindows]).
 *
 * Window filtering, ordering and the depth limit are adapted from Mika's ScreenReader (Apache-2.0,
 * see NOTICE). Modified by PhoneAgent contributors.
 */
internal object ScreenReader {
    /** Deepest node visited; deeper subtrees are cut (runaway custom views), their window read in part. */
    const val MAX_DEPTH: Int = 80

    /** Share of the display from which an unnamed leaf view is shown in [SnapshotDetail.BRIEF]. */
    const val OPAQUE_LEAF_SHARE: Float = 0.1f

    /** Thickest a system bar may be, as a share of the display's height (or width, for a side bar). */
    const val BAR_SHARE: Float = 0.1f

    private const val MIN_SIDE_PX = 2

    // TYPE_MAGNIFICATION_OVERLAY (API 33) is inlined; below 33 no window has that type, so it never matches.
    @SuppressLint("InlinedApi")
    private val SKIPPED_WINDOW_TYPES =
        setOf(
            AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY,
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER,
        )

    /**
     * Package of the top-most application window on the display, or `null` when there is none or
     * its package cannot be read. An app under that window is not taken for the one on top: a
     * launch is confirmed by this, as by [TreeRead.topApplication].
     */
    fun topPackage(windows: List<AccessibilityWindowInfo>): String? = topApplication(windows)?.second

    /**
     * The top-most application window on the display with its package, or `null` when there is
     * none or its package cannot be read: as [topPackage], not a window under it ([topApp]).
     */
    fun topApplication(windows: List<AccessibilityWindowInfo>): Pair<AccessibilityWindowInfo, String>? =
        topApplicationWindow(contentWindows(windows))?.let { window ->
            window.root
                ?.packageName
                ?.toString()
                ?.let { window to it }
        }

    /** The first application window of [content], top-most first. */
    private fun topApplicationWindow(content: List<AccessibilityWindowInfo>): AccessibilityWindowInfo? =
        content.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }

    /** The top-most application window whose package can be read, with that package. */
    fun topApp(windows: List<AccessibilityWindowInfo>): Pair<AccessibilityWindowInfo, String>? =
        contentWindows(windows)
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .firstNotNullOfOrNull { window ->
                window.root
                    ?.packageName
                    ?.toString()
                    ?.let { window to it }
            }

    /** Content windows (no keyboard, no overlays), top-most first. */
    fun contentWindows(windows: List<AccessibilityWindowInfo>): List<AccessibilityWindowInfo> =
        windows.filter { it.type !in SKIPPED_WINDOW_TYPES }.sortedByDescending { it.layer }

    /**
     * Every window of [windows] a touch may land on, top-most first: all of them, those the read
     * leaves out included (the soft keyboard, accessibility overlays of any app, this one's too,
     * the magnifier, the split-screen divider), as each of those takes the touches made on it.
     * The system gives accessibility services the windows that take touches, and some that may
     * take none (the focused window, the split-screen divider); those count as taking them where
     * their region says. Each one's [TouchWindow.area] is the region on the screen the system
     * gives for it (`getRegionInScreen`, API 30), the part of it that takes touches and is not
     * under a window above, holes left open; an empty region is a window whose place is not known
     * (its bounds are the bounds of that region, so they are empty too). Each one's package is
     * [packageOf] it, and whether its tree was walked is [walked] it.
     */
    fun touchWindows(
        windows: List<AccessibilityWindowInfo>,
        packageOf: (AccessibilityWindowInfo) -> String?,
        walked: (AccessibilityWindowInfo) -> Boolean,
    ): List<TouchWindow> =
        windows.sortedByDescending { it.layer }.map { window ->
            val keyboard = window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            val area = Region().also(window::getRegionInScreen)
            TouchWindow(window.id, area, keyboard, packageOf(window), walked(window))
        }

    /**
     * Whether [window] is a status or navigation bar: a system window spanning the display along
     * one edge, at most [BAR_SHARE] thick, that is not [ownPackage]'s (a floating control of this
     * app may have that shape).
     */
    fun isSystemBar(
        window: AccessibilityWindowInfo,
        geometry: DisplayGeometry,
        ownPackage: String,
    ): Boolean {
        val system = window.type == AccessibilityWindowInfo.TYPE_SYSTEM
        if (!system || window.root?.packageName?.toString() == ownPackage) return false
        val r = Rect().also(window::getBoundsInScreen)
        val (width, height) = geometry.width to geometry.height
        val acrossTopOrBottom =
            r.left <= 0 && r.right >= width && (r.top <= 0 || r.bottom >= height) && r.height() <= height * BAR_SHARE
        val alongASide =
            r.top <= 0 && r.bottom >= height && (r.left <= 0 || r.right >= width) && r.width() <= width * BAR_SHARE
        return acrossTopOrBottom || alongASide
    }

    /**
     * Reads [windows] of one display with size [geometry]; [ownPackage] is this app's; at most
     * [nodeBudget] node queries ([ScreenTimings.nodeBudget], at least 1). [going] is called before
     * each query of a window's root, of a node's child (the descendants naming a clickable
     * container too) and of the nodes labelling a text field ([NodeText.nameOf]), each one a
     * blocking call into the system (every node: such a call costs far more than the check): a
     * read its caller no longer wants ends there, with what [going] throws.
     */
    fun read(
        windows: List<AccessibilityWindowInfo>,
        geometry: DisplayGeometry,
        ownPackage: String,
        nodeBudget: Int = DEFAULT_NODE_BUDGET,
        going: () -> Unit = {},
    ): TreeRead {
        val all = contentWindows(windows)
        val bars = barsOf(all, geometry, ownPackage, going)
        val walker = Walker(geometry, nodeBudget, going)
        val packages = LinkedHashMap<Int, String?>()
        for (window in all) {
            going()
            packages[window.id] = window.root?.packageName?.toString()
        }
        val content = all.filter { it.id !in bars }
        var pkg: String? = null
        var topWindow: Int? = null
        val walked = HashSet<Int>()
        val partial = HashSet<Int>()
        for (window in content) {
            going()
            val root = window.root
            val windowPackage = packages[window.id]
            if (pkg == null && window.type == AccessibilityWindowInfo.TYPE_APPLICATION && windowPackage != null) {
                pkg = windowPackage
                topWindow = window.id
            }
            if (root != null) {
                // A window some node of which the node budget left unvisited was not walked: the
                // budget ran out in it, or before it.
                val unvisited = walker.unvisited
                val missed = walker.missed
                walker.visit(root, NodePlace(window.id, windowPackage, parent = null, depth = 0))
                if (walker.unvisited == unvisited) walked += window.id
                // A window some node of which was not walked for any reason was read in part.
                if (walker.missed != missed) partial += window.id
            } else if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                // An app's window or dialog whose root could not be read: none of it was read.
                partial += window.id
            }
        }
        val (elements, nodes) = walker.finish()
        val appOnTop = topApplicationWindow(all)
        return TreeRead(
            elements = elements,
            nodes = nodes,
            pkg = pkg,
            keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD },
            windows =
                WindowFacts(
                    packages = packages,
                    top = TopWindows(topWindow, appOnTop?.let { AppOnTop(packages[it.id]) }),
                    front = (content.firstOrNull { it.isFocused } ?: content.firstOrNull())?.let { packages[it.id] },
                    bars = bars,
                    partial = partial,
                    touch = touchWindows(windows, { packages.of(it, going) }, walked = { it.id in walked }),
                ),
        )
    }

    /** The ids of [windows] that are system bars ([isSystemBar]), [going] called before each. */
    private fun barsOf(
        windows: List<AccessibilityWindowInfo>,
        geometry: DisplayGeometry,
        ownPackage: String,
        going: () -> Unit,
    ): Set<Int> =
        windows
            .filter {
                going()
                isSystemBar(it, geometry, ownPackage)
            }.map { it.id }
            .toSet()

    /** [window]'s package as this map by window id has it; else read from its root, after [going]. */
    private fun Map<Int, String?>.of(
        window: AccessibilityWindowInfo,
        going: () -> Unit,
    ): String? {
        if (window.id in this) return this[window.id]
        going()
        return window.root?.packageName?.toString()
    }

    /**
     * One read's mutable state: the node budget ([NodeBudget], [nodeBudget] queries), what was
     * walked and what was kept so far; [going] is called before each child is queried and before
     * each name that queries the system ([NodeText.nameOf]). A child is not queried once the
     * budget is spent.
     */
    private class Walker(
        private val geometry: DisplayGeometry,
        nodeBudget: Int,
        private val going: () -> Unit,
    ) {
        /** A kept node before identities are known. */
        private class Kept(
            val element: UiElement,
            val target: NodeTarget,
            val place: NodePlace,
            val brief: Boolean,
            val whole: WholeTexts?,
        )

        /**
         * A walked node, kept or not (children out of view still tell rows apart); [identity] is
         * its identity without a context, the one it has or would have had kept; [kept] indexes
         * [Walker.kept]; [viewport] for a list; [bounds] and [depth] as [ReadNode] has them.
         */
        private class Walked(
            val identity: ElementIdentity,
            val label: String?,
            val shape: Identities.Shape,
            val parent: Int?,
            val kept: Int?,
            val viewport: Viewport?,
        ) {
            var bounds: Bounds? = null
            var depth = 0

            var node: AccessibilityNodeInfo? = null

            /** It has no label and does not react to the user. */
            var bare = false
            var cut = false

            /** For a child of a list, as [Identities.Loss.clipped]. */
            var clipped = false

            /** For a child of a list, as [Identities.Loss.besideGap]. */
            var besideGap = false

            /** For a list, how many of its children were walked so far. */
            var children = 0

            /** For a list, the index in [walked] of its child walked last. */
            var last: Int? = null

            /** For a list, the child after [last] could not be read: the next one walked is beside it. */
            var gap = false
        }

        private val kept = ArrayList<Kept>()
        private val walked = ArrayList<Walked>()

        // Indices in [walked] of the nodes being visited, outermost first.
        private val path = ArrayList<Int>()
        private val budget = NodeBudget(nodeBudget)

        /**
         * Grows as nodes are left unvisited because the node budget was spent (once for all the
         * children of a node it ran out at): only whether it grew over a window counts.
         */
        var unvisited = 0
            private set

        /**
         * Grows as nodes are not walked: deeper than [MAX_DEPTH], left by the node budget (as
         * [unvisited]), or a child that could not be read; only whether it grew over a window counts.
         */
        var missed = 0
            private set
        private var treeDepth = 0
        private val seen = HashSet<List<Any?>>()

        /** Visits [root], the root of a window, at [place]. */
        fun visit(
            root: AccessibilityNodeInfo,
            place: NodePlace,
        ) {
            if (budget.take()) walk(root, place, above = null) else leftUnvisited()
        }

        /** A node is left unvisited, the budget spent (in a walk, with the children after it). */
        private fun leftUnvisited() {
            missed++
            unvisited++
            markCut()
        }

        /**
         * Walks [node], queried out of the budget, at [place]; [above] is the index in [walked] of
         * the node above it.
         */
        private fun walk(
            node: AccessibilityNodeInfo,
            place: NodePlace,
            above: Int?,
        ) {
            if (treeDepth > MAX_DEPTH) {
                missed++
                markCut()
                return
            }
            val role = NodeFacts.roleOf(node)
            val label = NodeText.identityLabel(node)
            // Its own label at any length: a text field's name (the one blocking call a name
            // makes, after going), else the node's label; never what a container borrows.
            val wholeName = if (role == ElementRole.INPUT) NodeText.fieldName(node, going) else label
            // In its identity, a text field has the name it shows, cut as in the snapshot; any
            // other node its label at any length, without the text of visible descendants a
            // clickable container borrows (it changes as they scroll out of view; the
            // container's row holds all of them).
            val identity =
                ElementIdentity(
                    place.windowId,
                    role,
                    node.viewIdResourceName?.substringAfter(":id/")?.ifBlank { null },
                    if (role == ElementRole.INPUT) wholeName?.let(::shownText) else label,
                    context = null,
                )
            // A node not on the display, or too small to touch, is not kept: it is left out before
            // its name is read, which may query its descendants out of the budget.
            val pixels = if (node.isVisibleToUser) pixelsOf(node) else null
            val index = pixels?.let { keep(node, identity, place, wholeName, it) }
            val me = walked.size
            val shape = NodeFacts.shapeOf(node, role)
            val list = above?.let(walked::get)?.takeIf { it.shape.list }
            val viewport = if (shape.list) NodeFacts.viewportOf(node) else null
            val rect = Rect().also(node::getBoundsInScreen)
            walked += Walked(identity, label, shape, above, index, viewport)
            walked[me].bounds = geometry.clip(rect)?.let(geometry::normalize)
            walked[me].depth = treeDepth
            walked[me].node = node
            walked[me].bare = label == null && !NodeFacts.interactive(node)
            list?.let {
                walked[me].clipped = it.viewport?.clips(rect, first = it.children == 0) == true
                it.children++
                walked[me].besideGap = it.gap
                it.gap = false
                it.last = me
            }
            val childPlace =
                if (index == null) place else NodePlace(place.windowId, place.windowPackage, index, place.depth + 1)
            path += me
            treeDepth++
            for (i in 0 until node.childCount) {
                if (!budget.take()) {
                    // The budget is spent for good: the children after this one are not visited either.
                    leftUnvisited()
                    break
                }
                going()
                val child = node.getChild(i)
                if (child == null) {
                    missed++
                    markUnread()
                } else {
                    walk(child, childPlace, me)
                }
            }
            treeDepth--
            path.removeAt(path.lastIndex)
        }

        /**
         * A node was not walked: the nodes above it are incomplete up to the nearest list, which
         * keeps the rest of its rows; a list whose own child was not walked lost rows.
         */
        private fun markCut() {
            for (i in path.indices.reversed()) {
                val node = walked[path[i]]
                val list = node.shape.list
                if (!list || i == path.lastIndex) node.cut = true
                if (list) return
            }
        }

        /**
         * A child of the node being visited could not be read (`getChild` answered `null`): as
         * [markCut] for a node that is not a list; a list keeps its rows but for those of its
         * children walked right before and right after the one it lost, which it may belong with:
         * those children are [Walked.besideGap], whether they are lists or not.
         */
        private fun markUnread() {
            val node = walked[path.last()]
            if (!node.shape.list) return markCut()
            node.last?.let { walked[it].besideGap = true }
            node.gap = true
        }

        /** The kept nodes with their identities, and every node walked ([TreeRead.nodes]). */
        fun finish(): Pair<List<ReadElement>, List<ReadNode>> {
            val identities =
                Identities.of(
                    walked.map {
                        Identities.Facts(
                            it.identity,
                            it.label,
                            it.shape,
                            it.parent,
                            Identities.Loss(it.cut, it.clipped, it.besideGap),
                        )
                    },
                )
            val ofKept = arrayOfNulls<ElementIdentity>(kept.size)
            walked.forEachIndexed { i, node -> node.kept?.let { ofKept[it] = identities[i] } }
            val elements =
                kept.mapIndexed { i, k ->
                    ReadElement(k.element, k.target, k.place, k.brief, checkNotNull(ofKept[i]), k.whole)
                }
            val placeOf = { i: Int -> Triple(identities[i], walked[i].parent, walked[i].bounds) }
            val alike = walked.indices.groupingBy(placeOf).eachCount()
            val twin =
                walked.indices.map {
                    walked[it].bare && walked[it].bounds != null && alike.getValue(placeOf(it)) > 1
                }
            val nodes =
                walked.mapIndexed { i, w ->
                    val below = w.parent != null && twin[w.parent]
                    val held = w.node?.takeIf { twin[i] || below }?.let { HeldNode(it, twin[i]) }
                    ReadNode(identities[i], w.bounds, w.parent, w.depth, w.kept, held)
                }
            return elements to nodes
        }

        /** The part of [node] on the display, in pixels; `null` when there is none or it is too small to touch. */
        private fun pixelsOf(node: AccessibilityNodeInfo): Rect? =
            geometry.clip(Rect().also(node::getBoundsInScreen))?.takeIf {
                it.width() >= MIN_SIDE_PX &&
                    it.height() >= MIN_SIDE_PX
            }

        /**
         * Keeps [node], which shows on the display at [pixels], unless it repeats a kept one;
         * [wholeName] is its own label at any length (a text field's name), what its name is cut
         * from.
         */
        private fun keep(
            node: AccessibilityNodeInfo,
            identity: ElementIdentity,
            place: NodePlace,
            wholeName: String?,
            pixels: Rect,
        ): Int? {
            val role = identity.role
            val bounds = geometry.normalize(pixels)
            // A text field's name is its identity's: its label is not queried again.
            val name = if (role == ElementRole.INPUT) identity.name else NodeText.nameOf(node, role, budget, going)
            val value = NodeText.valueOf(node, role)
            val interactive = NodeFacts.interactive(node)
            val unique =
                bounds != null &&
                    // Nested views often repeat the same text in the same box; keep the outermost. Views
                    // that differ in taking clicks or long clicks or in being enabled are all kept: a
                    // press may reach any of them, so the snapshot and the policy must have each.
                    seen.add(
                        listOf(
                            place.windowId,
                            role,
                            name,
                            value,
                            interactive,
                            node.isClickable,
                            NodeFacts.takesLongClick(node),
                            node.isEnabled,
                            bounds,
                        ),
                    )
            if (!unique) return null
            val index = kept.size
            val element =
                UiElement(
                    ref = provisional(index),
                    role = role,
                    name = name,
                    value = value,
                    hint = NodeText.hintOf(node),
                    bounds = bounds,
                    states = NodeFacts.statesOf(node),
                    secret = node.isPassword,
                    parent = place.parent?.let(::provisional),
                    window = place.windowId,
                    resourceId = identity.resourceId,
                )
            val brief = name != null || interactive || opaqueLeaf(node, pixels)
            kept += Kept(element, NodeTarget(node, pixels), place, brief, wholeOf(node, role, wholeName))
            return index
        }

        private fun provisional(index: Int) = ElementRef("e${index + 1}")

        /**
         * The whole texts the element of [node] has cut: its own label [wholeName], and a text
         * field's text ([NodeText.fieldText]; none for a password); `null` when neither is cut.
         */
        private fun wholeOf(
            node: AccessibilityNodeInfo,
            role: ElementRole,
            wholeName: String?,
        ): WholeTexts? {
            val name = wholeName?.takeIf { it.length > NodeText.MAX_TEXT }
            val value =
                if (role ==
                    ElementRole.INPUT
                ) {
                    NodeText.fieldText(node)?.takeIf { it.length > NodeText.MAX_TEXT }
                } else {
                    null
                }
            return if (name == null && value == null) null else WholeTexts(name, value)
        }

        private fun opaqueLeaf(
            node: AccessibilityNodeInfo,
            pixels: Rect,
        ): Boolean {
            val share = pixels.width().toFloat() * pixels.height() / (geometry.width.toFloat() * geometry.height)
            return node.childCount == 0 && share >= OPAQUE_LEAF_SHARE
        }
    }
}
