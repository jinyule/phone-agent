package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.IdentityContext.Scope
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.Press
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Finding what a touch reaches past a clock that ticked: labels told without digits
 * ([LabelKey.withoutDigits]), a window's context keyed so too ([IdentityContext.digitless]), the
 * pairing by it ([RefCarrier.pair] with `withoutDigits`), and the check that tells such a find
 * apart ([PointCheck.found], and for all the presses of a point, `foundAt`).
 */
@RunWith(AndroidJUnit4::class)
class DigitlessMatchTest {
    private val host = FakeHost()

    /** A digit of another script: ARABIC-INDIC DIGIT THREE, and MATHEMATICAL BOLD DIGIT TWO (two UTF-16 units). */
    private val arabicThree = String(Character.toChars(0x0663))
    private val boldTwo = String(Character.toChars(0x1D7D0))
    private val mark = Char.MAX_VALUE.toString()

    @Test
    fun eachRunOfDigitsIsOneMark() {
        val cells =
            mapOf(
                "12:05" to "$mark:$mark",
                "9:59" to "$mark:$mark",
                "a1b22c" to "a${mark}b${mark}c",
                "剩余 ${arabicThree}0 秒" to "剩余 $mark 秒",
                "x$boldTwo${boldTwo}y" to "x${mark}y",
                "1$arabicThree$boldTwo" to mark,
                "确认订单" to "确认订单",
                "" to "",
            )

        assertEquals(cells, cells.mapValues { (label, _) -> LabelKey.withoutDigits(label) })
    }

    private val nodes = ArrayList<Identities.Facts>()

    private fun add(
        label: String?,
        parent: Int? = null,
        list: Boolean = false,
        interactive: Boolean = false,
    ): Int {
        nodes +=
            Identities.Facts(
                ElementIdentity(1, ElementRole.TEXT, resourceId = null, name = label, context = null),
                label = label,
                shape = Identities.Shape(list, interactive),
                parent = parent,
            )
        return nodes.lastIndex
    }

    /** The contexts of a window holding [window] labels and a list with one row holding [row] and a button. */
    private fun contexts(
        window: List<String>,
        row: String,
    ): Pair<IdentityContext, IdentityContext> {
        nodes.clear()
        val root = add(null)
        window.forEach { add(it, parent = root) }
        val feed = add(null, parent = root, list = true)
        val item = add(null, parent = feed)
        add(row, parent = item)
        add("Like", parent = item, interactive = true)
        val identities = Identities.of(nodes)
        return checkNotNull(identities[root].context) to checkNotNull(identities[item].context)
    }

    @Test
    fun aWindowsContextWithoutDigitsIsKeyedAsItsLabelsWithoutDigits() {
        val (ticked, row) = contexts(listOf("订单", "09:59"), "库存 12 件")
        val (later, otherRow) = contexts(listOf("订单", "10:00"), "库存 13 件")
        val (renamed, _) = contexts(listOf("确认订单", "10:00"), "库存 13 件")
        val (plain, plainRow) = contexts(listOf("订单"), "库存")

        assertNotEquals(ticked.key, later.key)
        assertEquals(ticked.digitless, later.digitless)
        assertEquals(LabelKey.of(listOf("订单", "$mark:$mark")), ticked.digitless)
        assertNotEquals("a word is not left out", ticked.digitless, renamed.digitless)
        assertEquals("no digit, no other key", plain.key, plain.digitless)
        assertEquals(Scope.ROW to row.key, row.scope to row.digitless)
        assertNotEquals("a row keeps its digits", row.digitless, otherRow.digitless)
        assertEquals(plainRow.key, plainRow.digitless)
        val (otherScript, _) = contexts(listOf("订单", "$arabicThree:$boldTwo"), "库存")
        val (otherLater, _) = contexts(listOf("订单", "$boldTwo:$arabicThree"), "库存")
        assertNotEquals(otherScript.key, otherLater.key)
        assertEquals("digits of any script are left out", otherScript.digitless, otherLater.digitless)
    }

    @Test
    fun anIdentityWithoutDigitsTakesItsWindowsContextWithoutDigitsOnly() {
        val (window, row) = contexts(listOf("09:59"), "库存 12 件")
        val (plain, _) = contexts(listOf("订单"), "库存")
        val of = { context: IdentityContext? -> ElementIdentity(1, ElementRole.BUTTON, "id", "12 条", context) }

        assertEquals(of(IdentityContext(Scope.WINDOW, window.digitless)), of(window).withoutDigits())
        val unchanged = listOf(of(row), of(plain), of(null))
        unchanged.forEach { assertSame(it, it.withoutDigits()) }
    }

    private fun text(
        said: String,
        bounds: Rect,
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    /** A clock showing [time], and a list whose two rows hold [stock] and a button each. */
    private fun page(
        time: String,
        stock: String = "库存 12 件",
    ): TreeRead {
        val row = { top: Int, said: String ->
            node("android.widget.FrameLayout", Rect(0, top, 1000, top + 200)).with(
                text(said, Rect(0, top, 600, top + 100)),
                button("加入", Rect(700, top, 900, top + 100), viewId = "add"),
            )
        }
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 400, 1000, 1000)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            }.with(row(400, stock), row(700, "库存 7 件"))
        host.show(text(time, Rect(0, 100, 1000, 200)), list)
        return ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
    }

    @Test
    fun withoutDigitsTheTickedWindowPairsAndARowWhoseDigitsChangedDoesNot() {
        val planned = RefCarrier.carry(null, page("09:59").nodes, 0).tree
        val ticked = page("10:00").nodes
        val restocked = page("10:00", stock = "库存 11 件").nodes

        val exact = RefCarrier.pair(planned, ticked)
        val loose = RefCarrier.pair(planned, ticked, withoutDigits = true)
        val restock = RefCarrier.pair(planned, restocked, withoutDigits = true)

        assertEquals("the clock ticked: nothing pairs", List(ticked.size) { RefCarrier.NONE }, exact.toList())
        // The clock's own name keeps its digits: it is another element.
        val clock = 1
        assertEquals(ticked.indices.map { if (it == clock) RefCarrier.NONE else it }, loose.toList())
        val firstRow = ticked.indices.filter { i -> generateSequence(i) { ticked[it].parent }.any { it == 3 } }
        assertEquals(
            ticked.indices.map { if (it == clock || it in firstRow) RefCarrier.NONE else it },
            restock.toList(),
        )
    }

    /** The fresh read of a clock and a button, and its elements with their own refs. */
    private fun read(): Pair<TreeRead, List<UiElement>> {
        host.show(text("10:00", Rect(0, 100, 1000, 200)), button("查看", Rect(200, 550, 800, 650), viewId = "open"))
        val read = ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
        return read to read.elements.map(ReadElement::element)
    }

    @Test
    fun aTouchFoundOnlyWithoutDigitsIsToldApartAndIsMovedForTheExactCheck() {
        val (read, elements) = read()
        val refs = elements.map(UiElement::ref)
        val none = List<ElementRef?>(refs.size) { null }
        val point = Target.Point(500, 300)
        val touch = Touch(point, GEOMETRY.toPixel(point), long = false)
        val seen = { carried: List<ElementRef?>, loose: () -> List<ElementRef?> ->
            val screen = Seen(elements, read.touchWindows, carried, SnapshotDetail.BRIEF, loose)
            val found = PointCheck.found(listOf(screen), read, touch, OWN)
            Triple(found.stale, found.match, PointCheck.check(listOf(screen), read, touch, OWN))
        }

        val window =
            read.elements
                .single { it.element.name == "查看" }
                .place.windowId
        val facts = read.windows
        val inPart =
            TreeRead(
                read.elements,
                read.pkg,
                read.keyboard,
                WindowFacts(facts.packages, facts.top, facts.front, facts.bars, facts.touch, setOf(window)),
                read.nodes,
            )
        val seenInPart = {
            val screen = Seen(elements, inPart.touchWindows, none, SnapshotDetail.BRIEF) { refs }
            val found = PointCheck.found(listOf(screen), inPart, touch, OWN)
            Triple(found.stale, found.match, PointCheck.check(listOf(screen), inPart, touch, OWN))
        }

        val cells =
            mapOf(
                "paired" to seen(refs) { error("not asked for when the pairing finds it") },
                "paired only without digits" to seen(none) { refs },
                "paired by neither" to seen(none) { none },
                "paired only without digits, in a window read in part" to seenInPart(),
            )

        assertEquals(
            mapOf(
                "paired" to Triple(null, TouchMatch.EXACT, null),
                "paired only without digits" to Triple(null, TouchMatch.DIGITS_ONLY, StaleReason.MOVED),
                "paired by neither" to Triple(StaleReason.MOVED, TouchMatch.EXACT, StaleReason.MOVED),
                "paired only without digits, in a window read in part" to
                    Triple(StaleReason.MOVED, TouchMatch.EXACT, StaleReason.MOVED),
            ),
            cells,
        )
    }

    @Test
    fun aSwipeOneOfWhosePressesIsFoundOnlyWithoutDigitsIsToldSo() {
        val press =
            node("android.view.View", Rect(400, 500, 600, 700)) {
                text = "长按"
                isLongClickable = true
            }
        val card =
            node("android.widget.FrameLayout", Rect(200, 400, 800, 800)) {
                contentDescription = "卡片"
                isClickable = true
            }.with(press)
        host.show(text("10:00", Rect(0, 100, 1000, 200)), card)
        val read = ScreenReader.read(host.windowsOn(0), GEOMETRY, OWN)
        val elements = read.elements.map(ReadElement::element)
        val refs = elements.map(UiElement::ref)
        // The card is paired; what takes the long press, inside it, only with digits left out.
        val carried = elements.map { it.ref.takeIf { _ -> it.name != "长按" } }
        val screen = Seen(elements, read.touchWindows, carried, SnapshotDetail.BRIEF) { refs }
        val point = Target.Point(500, 300)
        val aim = { presses: Set<Press> -> Aim.AtPixel(GEOMETRY.toPixel(point), point, listOf(screen), presses) }

        val cells =
            mapOf(
                "short" to foundAt(aim(setOf(Press.SHORT)), read, OWN),
                "long" to foundAt(aim(setOf(Press.LONG)), read, OWN),
                "both" to foundAt(aim(setOf(Press.SHORT, Press.LONG)), read, OWN),
                "both, the other way" to foundAt(aim(setOf(Press.LONG, Press.SHORT)), read, OWN),
                "no point" to foundAt(null, read, OWN),
            ).mapValues { (_, found) -> found.stale to found.match }

        assertEquals(
            mapOf(
                "short" to (null to TouchMatch.EXACT),
                "long" to (null to TouchMatch.DIGITS_ONLY),
                "both" to (null to TouchMatch.DIGITS_ONLY),
                "both, the other way" to (null to TouchMatch.DIGITS_ONLY),
                "no point" to (null to TouchMatch.EXACT),
            ),
            cells,
        )
    }
}
