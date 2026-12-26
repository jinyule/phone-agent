/*
 * Adapted from Mika, app/src/main/java/com/wangzan101/mika/cap/phone/a11y/ScreenReader.kt
 * (https://github.com/wangzan101/Mika, commit 9cef3750addd20b2af9e3214a8f5e56301670174),
 * Copyright 2026 wangzan101, licensed under the Apache License, Version 2.0 (see NOTICE): the
 * hint-as-text check of NodeText.fieldText and the descendant label of unnamed clickable
 * containers. Modified by PhoneAgent contributors: rewritten in English, merged into
 * PhoneAgent's own classes.
 */
package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState

/** What one accessibility node says about itself: role, states, interactivity. */
internal object NodeFacts {
    private const val CHROME_ROLE = "AccessibilityNodeInfo.chromeRole"
    private val LIST_CLASSES = listOf("RecyclerView", "ListView", "GridView", "ScrollView", "ViewPager")

    // Views that recycle or lazily load their children; nodes with collection info are lists too.
    private val COLLECTION_CLASSES = listOf("RecyclerView", "ListView", "GridView", "ViewPager", "ViewPager2")
    private val BACKWARD =
        setOf(
            AccessibilityAction.ACTION_SCROLL_BACKWARD.id,
            AccessibilityAction.ACTION_SCROLL_UP.id,
            AccessibilityAction.ACTION_SCROLL_LEFT.id,
        )
    private val FORWARD =
        setOf(
            AccessibilityAction.ACTION_SCROLL_FORWARD.id,
            AccessibilityAction.ACTION_SCROLL_DOWN.id,
            AccessibilityAction.ACTION_SCROLL_RIGHT.id,
        )
    private val SWITCH_CLASSES = listOf("Switch", "SwitchCompat", "SwitchMaterial")

    /** Role from the widget class alone, or `null` when the class says nothing. */
    private val CLASS_ROLES: List<Pair<(String) -> Boolean, ElementRole>> =
        listOf(
            { cls: String -> cls.endsWith("EditText") } to ElementRole.INPUT,
            { cls: String -> SWITCH_CLASSES.any(cls::endsWith) } to ElementRole.SWITCH,
            { cls: String -> cls.endsWith("RadioButton") } to ElementRole.RADIO,
            { cls: String -> cls.endsWith("CheckBox") } to ElementRole.CHECKBOX,
            { cls: String -> cls.endsWith("NumberPicker") } to ElementRole.PICKER,
            { cls: String -> cls.endsWith("ProgressBar") } to ElementRole.PROGRESS,
            { cls: String -> cls.endsWith("TabView") } to ElementRole.TAB,
        )

    /** Coarse role of [node]: editability and widget class first, then interaction, then content. */
    fun roleOf(node: AccessibilityNodeInfo): ElementRole {
        val cls = node.className?.toString().orEmpty()
        if (node.isEditable) return ElementRole.INPUT
        return CLASS_ROLES.firstOrNull { (test, _) -> test(cls) }?.second ?: behaviourRole(node, cls)
    }

    private fun behaviourRole(
        node: AccessibilityNodeInfo,
        cls: String,
    ): ElementRole =
        when {
            node.isCheckable -> ElementRole.CHECKBOX
            node.extras?.getCharSequence(CHROME_ROLE)?.toString() == "link" -> ElementRole.LINK
            isList(node, cls) -> ElementRole.LIST
            cls.endsWith("Button") || node.isClickable -> ElementRole.BUTTON
            cls.endsWith("ImageView") -> ElementRole.IMAGE
            !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank() -> ElementRole.TEXT
            node.childCount > 0 -> ElementRole.CONTAINER
            else -> ElementRole.OTHER
        }

    private fun isList(
        node: AccessibilityNodeInfo,
        cls: String,
    ): Boolean = node.isScrollable || node.collectionInfo != null || LIST_CLASSES.any(cls::endsWith)

    /**
     * What [node] (of role [role]) is for contexts ([Identities.of]): a list only when it recycles
     * or lazily loads its children (collection info, an adapter view, a pager); a scroll view holds
     * all of its content and is none.
     */
    fun shapeOf(
        node: AccessibilityNodeInfo,
        role: ElementRole,
    ): Identities.Shape {
        val cls = node.className?.toString().orEmpty()
        val list = role == ElementRole.LIST && (node.collectionInfo != null || COLLECTION_CLASSES.any(cls::endsWith))
        val interactive = node.isClickable || takesLongClick(node) || node.isCheckable
        return Identities.Shape(list, interactive)
    }

    /**
     * The viewport of list [node]: its bounds, its axis (sideways for a one-row collection and a
     * pager) and the ways it can still scroll, from its scroll actions.
     */
    fun viewportOf(node: AccessibilityNodeInfo): Viewport {
        val info = node.collectionInfo
        val cls = node.className?.toString().orEmpty()
        val sideways = (info != null && info.rowCount == 1 && info.columnCount != 1) || cls.endsWith("ViewPager")
        val actions = node.actionList.map { it.id }.toSet()
        return Viewport(
            Rect().also(node::getBoundsInScreen),
            sideways,
            back = actions.any(BACKWARD::contains),
            forward = actions.any(FORWARD::contains),
        )
    }

    /**
     * Whether [node] takes a long click: it says it is long-clickable, or takes clicks and offers the
     * action. An app may offer `ACTION_LONG_CLICK` and leave the flag unset (the system's file app
     * does, on each file), and the action works all the same. On a node that takes no clicks the offer
     * counts for nothing: its view takes no touch, so a touch there reaches what holds it, while the
     * policy takes a long-clickable element for the one the touch goes to. An input
     * ([ElementRole.INPUT]) counts by the flag alone: the policy judges a press on one by the input
     * itself, not by what lies in it.
     */
    fun takesLongClick(node: AccessibilityNodeInfo): Boolean =
        node.isLongClickable ||
            (
                node.isClickable &&
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK } &&
                    roleOf(node) != ElementRole.INPUT
            )

    /** Interaction states of [node]. */
    fun statesOf(node: AccessibilityNodeInfo): Set<ElementState> =
        buildSet {
            if (node.isClickable) add(ElementState.CLICKABLE)
            if (takesLongClick(node)) add(ElementState.LONG_CLICKABLE)
            if (node.isEditable) add(ElementState.EDITABLE)
            if (node.isScrollable) add(ElementState.SCROLLABLE)
            if (node.isFocused) add(ElementState.FOCUSED)
            if (node.isCheckable && isChecked(node)) add(ElementState.CHECKED)
            if (node.isSelected) add(ElementState.SELECTED)
            if (!node.isEnabled) add(ElementState.DISABLED)
        }

    /** Whether [node] reacts to the user: click, long-click, text, scroll, check or a range. */
    fun interactive(node: AccessibilityNodeInfo): Boolean =
        node.isClickable ||
            takesLongClick(node) ||
            node.isEditable ||
            node.isScrollable ||
            node.isCheckable ||
            node.rangeInfo != null

    /** Whether [node] is checked; API 36 replaced the boolean with a tri-state. */
    fun isChecked(node: AccessibilityNodeInfo): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
        } else {
            @Suppress("DEPRECATION")
            node.isChecked
        }
}

/**
 * What part of a list is in view ([box]), along which axis it scrolls ([sideways]) and whether it
 * can still scroll [back] and [forward]: which of its children its edge may have cut.
 */
internal class Viewport(
    private val box: Rect,
    private val sideways: Boolean,
    private val back: Boolean,
    private val forward: Boolean,
) {
    /**
     * Whether a child at [bounds] may have been cut by the list's edge: it reaches past the list,
     * or touches an edge the list can still scroll past, or is the [first] child of a list that
     * can scroll back (what came before it may have been taken out of the tree). Sideways both
     * edges count either way, as right-to-left lists scroll the other way round.
     */
    fun clips(
        bounds: Rect,
        first: Boolean,
    ): Boolean {
        val atStart = if (sideways) bounds.left <= box.left else bounds.top <= box.top
        val atEnd = if (sideways) bounds.right >= box.right else bounds.bottom >= box.bottom
        val backward = back || (sideways && forward)
        val onward = forward || (sideways && back)
        return !box.contains(bounds) || (backward && (first || atStart)) || (onward && atEnd)
    }
}

/**
 * The text facts of one node: name, value, hint (phase1 §4: secrets never leave the device).
 * The hint-as-text check and the descendant label are adapted from Mika's ScreenReader
 * (Apache-2.0, see NOTICE). Modified by PhoneAgent contributors.
 */
internal object NodeText {
    /** Longest name or value kept; longer text ends with an ellipsis. */
    const val MAX_TEXT: Int = 500

    /** Longest name a clickable container takes from its descendants. */
    const val MAX_AGGREGATE: Int = 120

    private const val AGGREGATE_DEPTH = 6
    private const val PERCENT = 100

    /**
     * Accessible name of [node] with role [role]; a clickable container without one takes its
     * descendants' text, each descendant queried out of [budget]: once it is spent, no more is
     * queried and the container has no name (`null`), whatever was found before: part of a name
     * may read as a whole word that names another action ("搜索" of "搜索 并发送").
     * [going] is called before each blocking call into the system this makes: each query of a
     * descendant, and the query of the nodes labelling a text field (on API 36 the system queries
     * all of them in that one call, without a check between them).
     */
    fun nameOf(
        node: AccessibilityNodeInfo,
        role: ElementRole,
        budget: NodeBudget,
        going: () -> Unit,
    ): String? {
        if (role == ElementRole.INPUT) return fieldName(node, going)?.let(::cap)
        val actionable = node.isClickable || NodeFacts.takesLongClick(node) || node.isCheckable
        return ownLabel(node)
            ?: if (actionable && role != ElementRole.LIST) descendantLabel(node, budget, going) else null
    }

    /** Current text of an editable [node], or the range position of a progress or slider; `null` for passwords. */
    fun valueOf(
        node: AccessibilityNodeInfo,
        role: ElementRole,
    ): String? {
        val range = node.rangeInfo
        return when {
            node.isPassword -> null
            role == ElementRole.INPUT -> fieldText(node)?.let(::cap)
            range == null -> null
            range.type == AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT -> "${range.current.toInt()}%"
            range.type == AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT -> range.current.toInt().toString()
            range.max > range.min -> "${((range.current - range.min) / (range.max - range.min) * PERCENT).toInt()}%"
            else -> range.current.toString()
        }
    }

    /**
     * The whole name of a text field [node], at any length: its description, else the text of the
     * node labelling it, queried after [going], else its supplemental description (what [nameOf]
     * cuts to [MAX_TEXT]). The last is where Chrome puts the name a web page gives a field (its
     * `aria-label`, `<label>`, title or placeholder) from API 36, the first level that has it;
     * below it such a field has no name.
     */
    fun fieldName(
        node: AccessibilityNodeInfo,
        going: () -> Unit,
    ): String? = whole(node.contentDescription) ?: labelOf(node, going) ?: whole(supplementOf(node))

    /** Placeholder of [node]: its hint text, or the text an editable field shows as hint. */
    fun hintOf(node: AccessibilityNodeInfo): String? =
        clean(node.hintText) ?: if (node.isEditable && node.isShowingHintText) clean(node.text) else null

    /** What the user sees as text in an editable [node]: empty while it shows its hint; `null` for password fields. */
    fun fieldText(node: AccessibilityNodeInfo): String? {
        val text = node.text?.toString()
        val hint = node.hintText?.toString()?.trim()
        return when {
            node.isPassword -> null

            node.isShowingHintText || text == null -> ""

            // Some fields report their hint as text without the showing-hint flag.
            !hint.isNullOrEmpty() && text.trim() == hint -> ""

            else -> text
        }
    }

    /** The node's own label: text, else content description; editable and password nodes only the description. */
    fun ownLabel(node: AccessibilityNodeInfo): String? = identityLabel(node)?.let(::cap)

    /** [ownLabel] at any length: what tells elements apart (never shown, never logged). */
    fun identityLabel(node: AccessibilityNodeInfo): String? =
        if (node.isPassword || node.isEditable) {
            whole(node.contentDescription)
        } else {
            whole(node.text) ?: whole(node.contentDescription)
        }

    private fun clean(text: CharSequence?): String? = whole(text)?.let(::cap)

    /**
     * Text of the node labelling [node] (`android:labelFor`), at any length, queried after [going];
     * API 36 allows several and deprecated the single getter.
     */
    private fun labelOf(
        node: AccessibilityNodeInfo,
        going: () -> Unit,
    ): String? {
        going()
        val label =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                node.labeledByList.firstOrNull()
            } else {
                @Suppress("DEPRECATION")
                node.labeledBy
            }
        return label?.let { whole(it.text) ?: whole(it.contentDescription) }
    }

    /**
     * Text of visible descendants, for a clickable container without its own label, cut to
     * [MAX_AGGREGATE]; `null` when there is none, or when [budget] ran out before all of it was
     * queried; [going] before each query.
     */
    private fun descendantLabel(
        node: AccessibilityNodeInfo,
        budget: NodeBudget,
        going: () -> Unit,
    ): String? {
        val parts = LinkedHashSet<String>()
        val whole = collectLabels(node, depth = 0, parts, budget, going)
        val joined = parts.joinToString(" ")
        return when {
            !whole || joined.isEmpty() -> null
            joined.length > MAX_AGGREGATE -> joined.take(MAX_AGGREGATE) + "…"
            else -> joined
        }
    }

    /**
     * Adds the labels below [parent] to [parts]; `false` when [budget] ran out before a child to
     * query (the children queried before it still give their labels).
     */
    private fun collectLabels(
        parent: AccessibilityNodeInfo,
        depth: Int,
        parts: MutableSet<String>,
        budget: NodeBudget,
        going: () -> Unit,
    ): Boolean {
        if (depth > AGGREGATE_DEPTH || parts.sumOf { it.length + 1 } > MAX_AGGREGATE) return true
        var whole = true
        val children = ArrayList<AccessibilityNodeInfo>()
        for (i in 0 until parent.childCount) {
            if (!budget.take()) {
                whole = false
                break
            }
            going()
            parent.getChild(i)?.takeIf { it.isVisibleToUser }?.let(children::add)
        }
        for (child in children) {
            ownLabel(child)?.let(parts::add)
            if (!collectLabels(child, depth + 1, parts, budget, going)) whole = false
        }
        return whole
    }
}

/**
 * The node queries one read may make, [limit] (at least 1, [ScreenTimings.nodeBudget]): each node
 * the walk visits and each child queried to name a clickable container ([NodeText.nameOf]) takes
 * one.
 */
internal class NodeBudget(
    private val limit: Int,
) {
    init {
        require(limit >= 1) { "A node budget must be at least 1, got $limit" }
    }

    private var used = 0

    /** Whether no query is left. */
    val spent: Boolean get() = used >= limit

    /** Takes one query; `false`, taking none, when the budget is [spent]. */
    fun take(): Boolean {
        if (spent) return false
        used++
        return true
    }
}

/** [text] as a name or value shows it: cut to [NodeText.MAX_TEXT], ending with an ellipsis when cut. */
internal fun shownText(text: String): String = cap(text)

/** [text] cut to [NodeText.MAX_TEXT], ending with an ellipsis when cut. */
private fun cap(text: String): String =
    if (text.length >
        NodeText.MAX_TEXT
    ) {
        text.take(NodeText.MAX_TEXT) + "…"
    } else {
        text
    }

/** [text] trimmed, `null` when nothing is left. */
private fun whole(text: CharSequence?): String? =
    text
        ?.toString()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

/** The supplemental description of [node], which API 36 added; `null` below it. */
private fun supplementOf(node: AccessibilityNodeInfo): CharSequence? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) node.supplementalDescription else null
