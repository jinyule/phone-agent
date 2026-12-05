package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ElementRisk
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.OcrLine
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.ScreenCoordinates
import dev.phoneagent.core.ports.ScreenPixels
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap

/**
 * What a touch activates and how risky that is.
 *
 * @property target the element [risk] comes from: the riskiest one the touch may reach (the
 *   smallest among equals); `null` when there is no element there, or when touching where it may
 *   reach none is more severe than activating any of them, so a spend is about what the page pays
 *   rather than about a control beside where it pays (policy-rules.md §2, §4).
 * @property riskiest the riskiest element the touch may reach (the smallest among equals), also
 *   when [target] is `null` because [risk] comes from where there is no element; `null` when it
 *   reaches none.
 * @property risk what the touch does, or `null` when ordinary: the most severe of what activating
 *   each element it may reach does and of touching where it may reach none.
 * @property reached every element the touch may reach with its own risk, smallest first; empty
 *   when there is none.
 * @property sends some reading of some element the touch may reach (of the text drawn there
 *   when there is none) sends, whatever [risk] is ([Hit.sends]): its card names the recipient and
 *   the draft (policy-rules.md §6.3).
 * @param texts computes [texts] when first asked for.
 */
internal class Assessment(
    val target: UiElement?,
    val riskiest: UiElement?,
    val risk: ElementRisk?,
    val reached: List<Reached>,
    val sends: Boolean,
    texts: () -> List<String>,
) {
    /** All visible text on what the touch may reach: names, content and OCR. */
    val texts: List<String> by lazy(texts)

    /** The kind of what the touch does: [risk]'s, or NAVIGATE when ordinary. */
    val kind: IntentKind
        get() = if (risk == null) IntentKind.NAVIGATE else risk.kind

    /** The elements of [reached]. */
    val candidates: List<UiElement>
        get() = reached.map(Reached::element)
}

/**
 * Where a touch lands and what it activates (policy-rules.md §2, §3). The screen format's ⚠
 * ([RulesLexicon]), the intent resolver and the hard rules all read it, so the mark and the verdict
 * agree; [Controls] turns the evidence on each control into its risk. A touch at a point is judged
 * by every cell it may go down in ([reach]), [unknownReachCells] either way on each axis on a
 * screen that does not say how its display takes touches. What is drawn there is collected once
 * per region and snapshot, and each control there is judged from what is drawn at the cells where
 * the touch lands on it and from what the control shows itself, read once per snapshot; a cell
 * without any element is judged as a touch where only what is drawn there is ([Judge],
 * policy-rules.md §2, §8).
 */
internal class Risks(
    private val controls: Controls,
    private val unknownReachCells: Int,
) {
    private val byRisk: Comparator<Reached> = compareBy { severity(it.risk?.kind) }
    private val judge = Judge(controls)

    /** Clicks of a control, by the control and the OCR lines at the point; read once per snapshot. */
    private val clicks = PerScreen { ConcurrentHashMap<Pair<UiElement, List<String>>, Assessment>() }

    /** Touches at a point, short and long; read once per snapshot. */
    private val touches = PerScreen { ConcurrentHashMap<Pair<Aim.Point, Boolean>, Assessment>() }

    /** Touches at a point that may be short or long; read once per snapshot. */
    private val either = PerScreen { ConcurrentHashMap<Aim.Point, Assessment>() }

    /** What is drawn in a region; collected once per snapshot. */
    private val drawn = PerScreen { ConcurrentHashMap<Bounds, Drawn>() }

    /** A tap aimed at [aim]; a long press when [long]. */
    fun tap(
        aim: Aim,
        long: Boolean,
        screen: ScreenSnapshot,
    ): Assessment =
        when (aim) {
            is Aim.Ref -> byRef(aim, long, screen)
            is Aim.Point -> at(aim, long, screen)
        }

    private fun byRef(
        aim: Aim.Ref,
        long: Boolean,
        screen: ScreenSnapshot,
    ): Assessment {
        val element = Elements.byRef(screen, aim.ref)
        return if (element == null) {
            assess(Under(emptyList(), oneCell()), null, screen)
        } else {
            press(element, long, screen)
        }
    }

    /** A short tap by ref on [element] ([press]). */
    fun activation(
        element: UiElement,
        screen: ScreenSnapshot,
    ): Assessment = press(element, long = false, screen)

    /**
     * A tap by ref on [element], as the actuator performs it: the click (the long click when
     * [long]) of the control that takes it ([Tree.clickTarget]), else a touch of the same kind at
     * [element]'s center cell, made as a tap at that point is. The click depends on the point only
     * through the OCR lines at its cell, so every element of one control is read once.
     */
    private fun press(
        element: UiElement,
        long: Boolean,
        screen: ScreenSnapshot,
    ): Assessment {
        val control = Tree.clickTarget(element, long, screen)
        val center = Geometry.center(element.bounds)
        return if (control == null) {
            at(center, long, screen)
        } else {
            val cell = Geometry.cell(center)
            val key = control to drawnAt(cell, screen).texts
            clicks.of(screen).computeIfAbsent(key) {
                assess(Under(listOf(Landing(control, oneCell())), BitSet()), cell, screen)
            }
        }
    }

    /**
     * A touch at [point], held when [long]: every control that may take it at a cell it may go
     * down in counts ([Tree.landings] in its [reach]), and the riskiest decides.
     */
    fun at(
        point: Aim.Point,
        long: Boolean,
        screen: ScreenSnapshot,
    ): Assessment =
        touches.of(screen).computeIfAbsent(point to long) {
            val region = reach(point, screen)
            assess(Tree.landings(screen, region, long), region, screen)
        }

    /**
     * A touch at [point] that may be any of [presses] (a swipe that presses there,
     * [Reading.presses]): every control that may take one of them at a cell it may go down in
     * counts ([Tree.landings] in its [reach] for each, at the cells where either lands on it),
     * and the riskiest decides. Without [Press.LONG] it is a tap there.
     */
    fun at(
        point: Aim.Point,
        presses: Set<Press>,
        screen: ScreenSnapshot,
    ): Assessment =
        if (Press.SHORT in presses && Press.LONG in presses) {
            either.of(screen).computeIfAbsent(point) {
                val region = reach(point, screen)
                val short = Tree.landings(screen, region, long = false)
                assess(either(short, Tree.landings(screen, region, long = true)), region, screen)
            }
        } else {
            at(point, Press.LONG in presses, screen)
        }

    /**
     * The cells a touch at [point] may go down in on [screen]'s display: on each axis
     * [ScreenPixels.reach] when the screen says how its display takes touches, else
     * [unknownReachCells] either way, within the screen.
     */
    private fun reach(
        point: Aim.Point,
        screen: ScreenSnapshot,
    ): Bounds {
        val touch = screen.touch
        val (across, down) =
            if (touch == null) {
                around(point.x, unknownReachCells) to around(point.y, unknownReachCells)
            } else {
                ScreenPixels.reach(point.x, touch.widthPx) to ScreenPixels.reach(point.y, touch.heightPx)
            }
        return Bounds(across.first, down.first, across.last, down.last)
    }

    /**
     * What Enter on [screen] presses: the focused control, as a tap by ref on it ([activation]);
     * `null` when nothing is focused or the focused element is an input.
     */
    fun pressed(screen: ScreenSnapshot): Assessment? {
        val focused = screen.elements.firstOrNull { ElementState.FOCUSED in it.states }
        return if (focused == null || Elements.editable(focused)) null else activation(focused, screen)
    }

    /** The visible text on [element], as a tap by ref at its center sees it ([Evidence.of]). */
    fun texts(
        element: UiElement,
        screen: ScreenSnapshot,
    ): List<String> =
        (controls.shown(element, screen) + drawnAt(Geometry.cell(Geometry.center(element.bounds)), screen).texts)
            .distinct()

    /**
     * The OCR lines in [region] ([Evidence.linesAt]), what they say, and what they say at each of
     * its cells ([Drawn]), collected once per region.
     */
    private fun drawnAt(
        region: Bounds,
        screen: ScreenSnapshot,
    ): Drawn =
        drawn.of(screen).computeIfAbsent(region) {
            Work.points.increment()
            drawnIn(it, Evidence.linesAt(it, screen)) { text -> controls.said(listOf(text), screen) }
        }

    /**
     * What a touch that lands as [under] says does: each element it lands on judged at the cells
     * where it does ([Judge.landing]), and the cells without any element ([Judge.bare]); the most
     * severe of all decides, and the riskiest element is the target unless those cells are more
     * severe than it.
     */
    private fun assess(
        under: Under,
        region: Bounds?,
        screen: ScreenSnapshot,
    ): Assessment {
        val drawn = if (region == null) NOTHING_DRAWN else drawnAt(region, screen)
        Work.judged.add(under.landings.size.toLong())
        val judged = under.landings.map { judge.landing(it, drawn, screen) }
        val riskiest = judged.maxWithOrNull(byRisk)
        val bare = judge.bare(under.bare, drawn, screen)
        val hit = firstMax(riskiest?.hit, bare)
        val target = riskiest?.element.takeIf { severity(riskiest?.hit?.kind) >= severity(bare?.kind) }
        val sends = judged.any(Reached::sends) || hit?.sends == true
        return Assessment(target, riskiest?.element, hit?.let(::asRisk), judged, sends) {
            val shown = judged.flatMap { controls.shown(it.element, screen) + drawn.texts } + drawn.texts
            Work.gathered.add(shown.size.toLong())
            shown.distinct()
        }
    }
}

/** A control a touch may reach, with what activating it does ([Controls.risk]). */
internal data class Reached(
    val element: UiElement,
    val hit: Hit?,
) {
    /** Its risk, or `null` when ordinary. */
    val risk: ElementRisk? = hit?.let(::asRisk)

    /** Some reading of it sends ([Hit.sends]). */
    val sends: Boolean = hit?.sends == true
}

/** The cells [cells] either way of [cell], within the screen. */
private fun around(
    cell: Int,
    cells: Int,
): IntRange = (cell - cells).coerceAtLeast(0)..(cell + cells).coerceAtMost(ScreenCoordinates.MAX)

/** [hit] as the risk of activating an element. */
private fun asRisk(hit: Hit): ElementRisk = ElementRisk(hit.kind, hit.matched)

/**
 * The OCR lines in a region and what they say, and the region's cells grouped by the lines over
 * them: what is drawn at a cell is what its group says.
 *
 * @property texts the lines' texts, in reading order.
 * @property said what [texts] say.
 * @property groups the cells over which the same lines are, each set once, with what those say.
 */
private class Drawn(
    val texts: List<String>,
    val said: Said,
    val groups: List<Group>,
) {
    /** What the lines over the cells of the groups in [met] say, all of [said] when [met] is every group. */
    fun over(met: List<Group>): Said =
        if (met.size == groups.size) said else met.fold(NOTHING_SAID) { together, group -> together.then(group.said) }
}

/** Cells of a region with the same OCR lines over them, and what those say, in reading order. */
private class Group(
    val cells: BitSet,
    val said: Said,
) {
    /**
     * This group once a line that says [line] is read over [over]: the cells it covers, with
     * [line] after what is drawn there, and the cells it does not.
     */
    fun split(
        over: BitSet,
        line: Said,
    ): List<Group> {
        if (!cells.intersects(over)) return listOf(this)
        val rest = minus(cells, over)
        return if (rest.isEmpty) {
            listOf(Group(cells, said.then(line)))
        } else {
            listOf(Group(both(cells, over), said.then(line)), Group(rest, said))
        }
    }
}

/**
 * What [lines], the OCR lines with a cell in [region], say there and at each of its cells
 * ([Drawn]); [said] reads one text. Each line splits the groups made so far ([Work.groups]),
 * whose number is at most the region's cells, which [Cells] bounds.
 */
private fun drawnIn(
    region: Bounds,
    lines: List<OcrLine>,
    said: (String) -> Said,
): Drawn {
    val cells = Cells(region)
    var all = NOTHING_SAID
    var groups = listOf(Group(cells.all(), NOTHING_SAID))
    for (line in lines) {
        val one = said(line.text)
        val over = cells.cover(line.bounds)
        all = all.then(one)
        groups = groups.flatMap { it.split(over, one) }
        Work.groups.increment()
    }
    return Drawn(lines.map(OcrLine::text), all, groups)
}

/** A single cell, the first of its region. */
private fun oneCell(): BitSet = BitSet().apply { set(0) }

/**
 * A touch that may be [short] or [long] ([Risks.at]): every element either lands on, at every cell
 * where either does, those of [short] first; the cells without any element are the same for both.
 */
private fun either(
    short: Under,
    long: Under,
): Under {
    val cells = LinkedHashMap<UiElement, BitSet>()
    for (landing in short.landings + long.landings) {
        cells.getOrPut(landing.element, ::BitSet).or(landing.cells)
    }
    return Under(cells.map { (element, at) -> Landing(element, at) }, short.bare)
}

/** Nothing drawn: a touch without a point, at one cell. */
private val NOTHING_DRAWN = Drawn(emptyList(), NOTHING_SAID, listOf(Group(oneCell(), NOTHING_SAID)))

/**
 * Judges what a touch lands on from what is drawn where it lands (policy-rules.md §2, §3): an
 * element by what is drawn at the cells where the touch lands on it, and the cells without any
 * element as a touch where only what is drawn there is ([Controls.ofText]); never less severely
 * than a touch at any one of those cells alone. What is drawn at all of them is read together,
 * and more text only makes a reading more severe but for two: no text at all (an icon's resource
 * id, a control without text on a payment page) and one text alone (a strong word as a control's
 * own label). So where the cells met are drawn on differently, each group of them without text
 * is also read as no text and each with one text as that text alone, the most severe deciding.
 * An element is read without text once per snapshot, and with each text alone once
 * ([Work.judged]).
 */
private class Judge(
    private val controls: Controls,
) {
    private val blanks = PerScreen { ConcurrentHashMap<UiElement, Reached>() }
    private val singles = PerScreen { ConcurrentHashMap<Pair<UiElement, String>, Reached>() }

    /** The element of [landing], judged by what [drawn] draws at its cells. */
    fun landing(
        landing: Landing,
        drawn: Drawn,
        screen: ScreenSnapshot,
    ): Reached {
        val element = landing.element
        val met = drawn.groups.filter { it.cells.intersects(landing.cells) }
        val together = controls.risk(element, drawn.over(met), screen)
        if (met.size == 1) return Reached(element, together)
        val apart =
            met.map { group ->
                val single = group.said.single
                when {
                    group.said.isEmpty -> blank(element, screen)
                    single != null -> oneText(element, single, group.said, screen)
                    else -> null
                }
            }
        return Reached(element, apart.fold(together, ::firstMax))
    }

    /** A touch at [cells], where there is no element, by what [drawn] draws there; `null` when there are none. */
    fun bare(
        cells: BitSet,
        drawn: Drawn,
        screen: ScreenSnapshot,
    ): Hit? {
        if (cells.isEmpty) return null
        val met = drawn.groups.filter { it.cells.intersects(cells) }
        val blank = if (met.any { it.said.isEmpty }) controls.ofText(NOTHING_SAID, screen) else null
        return firstMax(controls.ofText(drawn.over(met), screen), blank)
    }

    private fun blank(
        element: UiElement,
        screen: ScreenSnapshot,
    ): Hit? =
        blanks
            .of(screen)
            .computeIfAbsent(element) {
                Work.judged.increment()
                Reached(it, controls.risk(it, NOTHING_SAID, screen))
            }.hit

    private fun oneText(
        element: UiElement,
        text: String,
        said: Said,
        screen: ScreenSnapshot,
    ): Hit? =
        singles
            .of(screen)
            .computeIfAbsent(element to text) {
                Work.judged.increment()
                Reached(element, controls.risk(element, said, screen))
            }.hit
}

/** The text evidence on a control. */
internal object Evidence {
    /**
     * What [element] shows: what it shows itself ([shown]) and the OCR lines at [point]'s cell.
     * Inside a container that takes no click, only the point counts.
     */
    fun of(
        element: UiElement,
        point: Aim.Point?,
        screen: ScreenSnapshot,
    ): List<String> =
        (shown(element, screen) + if (point == null) emptyList() else drawnAt(Geometry.cell(point), screen)).distinct()

    /**
     * What [element] shows itself: its name, the names in its content ([Elements.content]), and,
     * when it is a control the tree gives no text at all, the OCR lines inside it (a drawn button).
     */
    fun shown(
        element: UiElement,
        screen: ScreenSnapshot,
    ): List<String> {
        val own = listOfNotNull(element.name?.takeIf(String::isNotBlank)) + Elements.content(element, screen)
        val drawnButton = own.isEmpty() && Elements.clickable(element)
        val inside =
            if (drawnButton) {
                val lines = screen.ocr.orEmpty()
                Work.ocr.add(lines.size.toLong())
                lines.filter { Geometry.inside(it.bounds, element.bounds) }.map { it.text }
            } else {
                emptyList()
            }
        return (own + inside).distinct()
    }

    /** The texts of the OCR lines with a cell in [region] ([linesAt]). */
    fun drawnAt(
        region: Bounds,
        screen: ScreenSnapshot,
    ): List<String> = linesAt(region, screen).map(OcrLine::text)

    /** The OCR lines with a cell in [region], in reading order. */
    fun linesAt(
        region: Bounds,
        screen: ScreenSnapshot,
    ): List<OcrLine> {
        val lines = screen.ocr.orEmpty()
        Work.ocr.add(lines.size.toLong())
        return lines.filter { Geometry.meet(it.bounds, region) }
    }
}

/**
 * Least to most severe: which of several risks counts, and how far a declared risk class raises an
 * intent. Each kind is asked about at every level and in every case the one before it is (the
 * confirmation matrix, policy-rules.md §6.1 第 4 步): sending asks at 谨慎 and once per app at
 * 标准, changing settings and deleting at 谨慎 and 标准, spending at every level; so the most
 * severe of several risks found gives the strictest verdict.
 */
private val SEVERITY: List<IntentKind> =
    listOf(
        IntentKind.READ,
        IntentKind.NAVIGATE,
        IntentKind.INPUT,
        IntentKind.OUTWARD,
        IntentKind.SETTINGS,
        IntentKind.DELETE,
        IntentKind.SPEND,
    )

/** The rank of [kind] in [SEVERITY]; no risk ranks lowest. */
internal fun severity(kind: IntentKind?): Int = SEVERITY.indexOf(kind)

/**
 * The more severe of [first] and [next], [first] among equals; it [Hit.sends] when either does,
 * so what the other one says about sending is kept.
 */
internal fun firstMax(
    first: Hit?,
    next: Hit?,
): Hit? =
    when {
        first == null -> {
            next
        }

        next == null -> {
            first
        }

        else -> {
            val max = if (severity(next.kind) > severity(first.kind)) next else first
            if (max.sends || !(first.sends || next.sends)) max else max.copy(sends = true)
        }
    }
