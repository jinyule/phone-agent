package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rejudge
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/** A contact come in at the top of the list on a later read. */
private const val HEAD = "联系人戊"

/** A line come in above the list on a later read. */
private const val ABOVE = "新来的一行"

/**
 * A send whose recipient is in a row of a list, on the real port and the production rules, at both
 * details: the list and the row containers a brief read leaves out still bind it. Allowed (in 自主)
 * or approved (in 标准, then allowed on a fresh read, the re-check's S'), and made once the page
 * changed: at execution, judged again on the port's read ([rejudge]), it is not made (REJUDGED, no
 * stroke); approved, the re-check on a read made after the change asks again. A change in another
 * row of a list without a field does not bind it. Every read the port makes, at either detail, as
 * planned, as S' and as E, gives the lists ([ScreenSnapshot.lists]), by the refs the snapshot shows
 * (not the positions of this read) and for its elements only, in reading order.
 */
@RunWith(AndroidJUnit4::class)
class ListRowBindingTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    private val rejudged = ActionOutcome.Status.StaleRef(StaleReason.REJUDGED) to 0
    private val made = ActionOutcome.Status.Ok to 1

    private fun text(
        said: String,
        bounds: Rect,
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    private fun draft(bounds: Rect): AccessibilityNodeInfo =
        node("android.widget.EditText", bounds) {
            text = "同一份测试草稿"
            isEditable = true
            isFocused = true
        }

    private fun row(
        top: Int,
        bottom: Int,
        vararg inside: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo = node("android.widget.FrameLayout", Rect(0, top, 1000, bottom)).with(*inside)

    /** A form laid out as one list that does not scroll (it fits): the [recipient] row, 发送 and the draft field. */
    private fun FakeHost.form(recipient: String) {
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 300, 1000, 1100)) {
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(3, 1, false)
            }.with(
                row(350, 450, text(recipient, Rect(100, 360, 900, 430))),
                row(535, 675, button("发送", Rect(480, 550, 530, 650), viewId = "send")),
                row(870, 1030, draft(Rect(100, 900, 900, 1000))),
            )
        show(text("批量消息", Rect(100, 100, 900, 170)), list)
    }

    /**
     * A form laid out as one list that does not scroll: the [recipient] in a row of it, the draft
     * field in a list of its own (an attachment strip) in another row; 发送 below the list.
     */
    private fun FakeHost.nestedForm(recipient: String) {
        val strip =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 600, 1000, 900)) {
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(1, 1, false)
            }.with(row(600, 900, draft(Rect(100, 650, 900, 850))))
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 300, 1000, 1100)) {
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(2, 1, false)
            }.with(
                row(350, 450, text(recipient, Rect(100, 360, 900, 430))),
                row(500, 1000, strip),
            )
        show(text("批量消息", Rect(100, 100, 900, 170)), list, button("发送", Rect(700, 1200, 950, 1300), viewId = "send"))
    }

    /**
     * A contact list whose rows, plain containers, each hold a name and a 发送 button ([first] in
     * the first row, [second] in the other); the draft field is below the list. [above], a line
     * come in at the top, if any; [head], a row with a name alone come in at the top of the list, if
     * any, the rows below it moved down by one.
     */
    private fun FakeHost.contacts(
        first: String,
        second: String = "联系人丙",
        above: String? = null,
        head: String? = null,
    ) {
        val heads = listOfNotNull(head?.let { row(300, 450, text(it, Rect(100, 320, 600, 430))) })
        val y = if (head == null) 0 else 150
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 300, 1000, 1500)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
            }.with(
                *heads.toTypedArray(),
                row(
                    300 + y,
                    450 + y,
                    text(first, Rect(100, 320 + y, 600, 430 + y)),
                    button("发送", Rect(700, 320 + y, 950, 430 + y), viewId = "send"),
                ),
                row(
                    450 + y,
                    600 + y,
                    text(second, Rect(100, 470 + y, 600, 580 + y)),
                    button("发送", Rect(700, 470 + y, 950, 580 + y), viewId = "send"),
                ),
            )
        val top = listOfNotNull(above?.let { text(it, Rect(100, 20, 900, 80)) })
        show(*top.toTypedArray(), text("分享给", Rect(100, 100, 900, 170)), list, draft(Rect(50, 1700, 950, 1800)))
    }

    /**
     * Forwarding: the chosen recipient [to] in a list of its own (one row, a name), the draft field
     * and 发送 below it, outside the list.
     */
    private fun FakeHost.forward(to: String) {
        val chosen =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 200, 1000, 400)) {
                isScrollable = true
                collectionInfo = AccessibilityNodeInfo.CollectionInfo(1, -1, false)
            }.with(row(200, 400, text(to, Rect(20, 220, 380, 380))))
        show(
            text("转发给", Rect(100, 40, 600, 100)),
            chosen,
            draft(Rect(50, 1700, 800, 1800)),
            button("发送", Rect(850, 1700, 990, 1800), viewId = "send"),
        )
    }

    private fun tap(planned: ScreenSnapshot): ToolCall {
        val at =
            planned.elements
                .first { it.name == "发送" }
                .bounds
                .center()
        val args =
            mapOf(
                "screen" to JsonPrimitive(planned.id.value),
                "x" to JsonPrimitive(at.x),
                "y" to JsonPrimitive(at.y),
            )
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_tap", JsonObject(args), "发消息")
    }

    private fun context(
        level: SecurityLevel,
        screen: ScreenSnapshot,
    ) = PolicyContext(task, level, unattended = false, screen = screen, operatedPackages = setOf(APP))

    private fun judged(
        call: ToolCall,
        ctx: PolicyContext,
    ): Verdict = rules.engine.evaluate(call, rules.resolver.resolve(call, RiskClass.WRITE, ctx.screen), ctx)

    /** Every screen the port read in a cell, by what it was read as: planned, S' or E. */
    private val reads = mutableListOf<Pair<String, ScreenSnapshot>>()

    /** The card [call] asks for on [planned], approved, and the read it was asked on. */
    private fun approval(
        call: ToolCall,
        planned: ScreenSnapshot,
    ): PolicyContext {
        val card = (judged(call, context(SecurityLevel.STANDARD, planned)) as Verdict.Confirm).card
        val asked = JudgedRead(planned, rules.resolver.resolve(call, RiskClass.WRITE, planned))
        return context(SecurityLevel.STANDARD, planned).copy(approved = card, approvedOn = asked)
    }

    /**
     * Shows [page] (before), plans the tap on it at [detail], has it allowed (in 自主) or approved
     * (in 标准, then allowed on a fresh read), shows [page] [changed] or not, and taps: the status
     * and the strokes made.
     */
    private suspend fun TestScope.made(
        page: FakeHost.(changed: Boolean) -> Unit,
        approve: Boolean,
        detail: SnapshotDetail,
        changed: Boolean,
    ): Pair<ActionOutcome.Status, Int> {
        val host = FakeHost()
        val port = mainPort(host)
        host.page(false)
        val planned = port.snapshot(SnapshotOptions(detail = detail)).also { reads += "planned" to it }
        val call = tap(planned)
        val allowedIn =
            if (approve) {
                val fresh = port.snapshot(SnapshotOptions(detail = detail)).also { reads += "S'" to it }
                approval(call, planned).copy(screen = fresh)
            } else {
                context(SecurityLevel.AUTONOMOUS, planned)
            }
        assertEquals("allowed first", Verdict.Allow, judged(call, allowedIn))
        host.page(changed)
        val check =
            object : ActionCheck {
                override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

                override suspend fun proceed(
                    read: ScreenSnapshot,
                    match: TouchMatch,
                ): Boolean {
                    reads += "E" to read
                    return rejudge(
                        call,
                        RiskClass.WRITE,
                        read,
                        match,
                        allowedIn,
                        rules.resolver,
                        rules.engine,
                    ).verdict ==
                        Verdict.Allow
                }
            }
        val target =
            planned.elements
                .first { it.name == "发送" }
                .bounds
                .center()
        val outcome = port.act(UiAction.Tap(target), planned.id, allowedIn.screen!!.id, check)
        return outcome.status to host.gestures.size
    }

    /**
     * Approved on [page] at [detail], re-checked on a read of [page] [changed] or not: "ask" for
     * the approved card again, "allow", else the verdict.
     */
    private suspend fun TestScope.rechecked(
        page: FakeHost.(changed: Boolean) -> Unit,
        detail: SnapshotDetail,
        changed: Boolean,
    ): String {
        val host = FakeHost()
        val port = mainPort(host)
        host.page(false)
        val planned = port.snapshot(SnapshotOptions(detail = detail)).also { reads += "planned" to it }
        val call = tap(planned)
        val approved = approval(call, planned)
        host.page(changed)
        val fresh = port.snapshot(SnapshotOptions(detail = detail)).also { reads += "S'" to it }
        val verdict = judged(call, approved.copy(screen = fresh))
        return when {
            verdict == Verdict.Allow -> "allow"
            verdict == Verdict.Confirm(approved.approved!!) -> "ask"
            else -> verdict.toString()
        }
    }

    /** Per detail: made without and with an approval, then asked again on the re-check, changed and unchanged. */
    private suspend fun TestScope.cells(page: FakeHost.(changed: Boolean) -> Unit): List<Any> =
        SnapshotDetail.entries.flatMap { detail ->
            listOf(false, true).flatMap { approve ->
                listOf(made(page, approve, detail, changed = true), made(page, approve, detail, changed = false))
            } + listOf(rechecked(page, detail, changed = true), rechecked(page, detail, changed = false))
        }

    private val bound = List(2) { listOf(rejudged, made, rejudged, made, "ask", "allow") }.flatten()

    @Test
    fun aRecipientRowOfAFormListThatDoesNotScrollBindsTheSend() =
        runTest(timeout = 90.seconds) {
            assertEquals(bound, cells { form(if (it) "收件人 测试乙" else "收件人 测试甲") })
        }

    @Test
    fun aRecipientRowOfAFormListWhoseDraftFieldIsInAListInsideItBindsTheSend() =
        runTest(timeout = 90.seconds) {
            assertEquals(bound, cells { nestedForm(if (it) "收件人 测试乙" else "收件人 测试甲") })
        }

    @Test
    fun theNameInTheRowOfTheSendBindsIt() =
        runTest(timeout = 90.seconds) {
            // At execution the port's pairing already stops it: the row's own text is part of its
            // identity. The re-check by point has nothing but the binding.
            val moved = ActionOutcome.Status.StaleRef(StaleReason.MOVED) to 0
            val expected = List(2) { listOf(moved, made, moved, made, "ask", "allow") }.flatten()
            assertEquals(expected, cells { contacts(if (it) "联系人乙" else "联系人甲") })
        }

    @Test
    fun anElementIsInEveryListAboveItOutermostFirstEachWithItsRow() =
        runTest(timeout = 90.seconds) {
            val host = FakeHost()
            val inner =
                node("androidx.recyclerview.widget.RecyclerView", Rect(0, 400, 1000, 700)) {
                    collectionInfo = AccessibilityNodeInfo.CollectionInfo(2, 1, false)
                }.with(
                    row(400, 550, text("子一", Rect(100, 420, 900, 530))),
                    row(550, 700, text("子二", Rect(100, 570, 900, 680))),
                )
            val outer =
                node("androidx.recyclerview.widget.RecyclerView", Rect(0, 300, 1000, 1500)) {
                    isScrollable = true
                    collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
                }.with(
                    row(300, 700, text("甲", Rect(100, 310, 900, 390)), inner),
                    row(700, 900, text("乙", Rect(100, 720, 900, 880))),
                    text("丙", Rect(100, 920, 900, 1000)),
                )
            host.show(text("标题", Rect(100, 100, 900, 170)), outer)
            for (detail in SnapshotDetail.entries) {
                val read = mainPort(host).snapshot(SnapshotOptions(detail = detail))
                val lists = checkNotNull(read.lists)

                fun of(name: String) = lists[read.elements.first { it.name == name }.ref].orEmpty()
                val one = of("子一")
                val two = of("子二")
                val a = of("甲")
                val b = of("乙")
                val c = of("丙")
                assertEquals("$detail", listOf(2, 2, 1, 1, 1), listOf(one, two, a, b, c).map { it.size })
                assertEquals("$detail", emptyList<Any>(), of("标题"))
                assertEquals("$detail", read.elements.map { it.ref }.filter { it in lists }, lists.keys.toList())
                // One outer list; 子一, 子二 and 甲 in its first row, 乙 and 丙 in rows of their own.
                assertEquals("$detail", setOf(a[0].list), setOf(one[0].list, two[0].list, b[0].list, c[0].list))
                assertEquals("$detail", listOf(a[0].row, a[0].row), listOf(one[0].row, two[0].row))
                assertEquals("$detail", 3, setOf(a[0].row, b[0].row, c[0].row).size)
                // The inner list, another one, with 子一 and 子二 in rows of their own.
                assertEquals("$detail", one[1].list, two[1].list)
                assertEquals("$detail", 2, setOf(a[0].list, one[1].list).size)
                assertEquals("$detail", 2, setOf(one[1].row, two[1].row).size)
            }
        }

    @Test
    fun everyReadOfThePortGivesTheLists() =
        runTest(timeout = 90.seconds) {
            for (detail in SnapshotDetail.entries) {
                reads.clear()
                made({ form("收件人 测试甲") }, approve = true, detail, changed = false)
                rechecked({ form("收件人 测试甲") }, detail, changed = false)
                assertEquals("$detail", listOf("planned", "S'", "E", "planned", "S'"), reads.map { it.first })
                for ((read, screen) in reads) {
                    val recipient = screen.elements.first { it.name == "收件人 测试甲" }
                    assertEquals("$detail $read", 1, screen.lists?.get(recipient.ref)?.size)
                }
            }
        }

    @Test
    fun aChosenRecipientInAListOfItsOwnDoesNotBindTheSend() =
        runTest(timeout = 90.seconds) {
            // A known boundary (policy-rules §6.5): the list holds neither a field nor the send, so
            // the re-check by point sees no change of recipient.
            val asked =
                SnapshotDetail.entries.map { detail ->
                    rechecked({ changed -> forward(if (changed) "测试乙" else "测试甲") }, detail, true)
                }
            assertEquals(listOf("allow", "allow"), asked)
        }

    @Test
    fun aNameInAnotherRowOfAListWithoutAFieldDoesNotBindTheSend() =
        runTest(timeout = 90.seconds) {
            val asked =
                SnapshotDetail.entries.map { detail ->
                    rechecked({ changed -> contacts("联系人甲", if (changed) "联系人丁" else "联系人丙") }, detail, true)
                }
            assertEquals(listOf("allow", "allow"), asked)
        }

    /**
     * The contact list read once, then with a line come in [above] it or a row come in at its
     * [head]: every element after it has a ref other than its position. Above the list, the line
     * renumbers the whole window in reading order (a label outside lists changed); at the head, the
     * rows carried over keep their refs and the row, read before them, has a ref after theirs (a new
     * element gets a number above all handed out before).
     */
    private suspend fun TestScope.shifted(
        host: FakeHost,
        detail: SnapshotDetail,
        above: String? = null,
        head: String? = null,
    ): Pair<AndroidScreen, ScreenSnapshot> {
        val port = mainPort(host)
        host.contacts("联系人甲")
        port.snapshot(SnapshotOptions(detail = detail))
        host.contacts("联系人甲", above = above, head = head)
        val read = port.snapshot(SnapshotOptions(detail = detail))
        assertNotEquals("$detail", read.elements.indices.map { "e${it + 1}" }, read.elements.map { it.ref.value })
        return port to read
    }

    @Test
    fun theListsGoByTheRefsTheSnapshotShowsAndOnlyItsElements() =
        runTest(timeout = 90.seconds) {
            for (detail in SnapshotDetail.entries) {
                val (_, read) = shifted(FakeHost(), detail, head = HEAD)
                val lists = checkNotNull(read.lists)
                val names = read.elements.associate { it.ref to it.name }
                assertTrue("$detail", read.elements.map { it.ref }.containsAll(lists.keys))
                // In reading order, not by ref: the row come in at the top has the latest ref.
                assertEquals("$detail", read.elements.map { it.ref }.filter { it in lists }, lists.keys.toList())
                val byRef = lists.keys.sortedBy { it.value.drop(1).toInt() }
                assertNotEquals("$detail", byRef, lists.keys.toList())
                // The rows, plain containers without a name, are elements of a full read only.
                val rows = if (detail == SnapshotDetail.FULL) setOf(null) else emptySet()
                val shown = setOf(HEAD, "联系人甲", "发送", "联系人丙") + rows
                assertEquals("$detail", shown, lists.keys.map { names[it] }.toSet())
                assertEquals("$detail", 1, lists[read.elements.first { it.name == "联系人甲" }.ref]?.size)
            }
        }

    @Test
    fun aSendPlannedOnAReadWhoseRefsAreNotPositionsIsBoundByTheNameInItsRow() =
        runTest(timeout = 90.seconds) {
            val asked =
                SnapshotDetail.entries.flatMap { detail ->
                    listOf(true, false).map { changed ->
                        val host = FakeHost()
                        val (port, planned) = shifted(host, detail, above = ABOVE)
                        val call = tap(planned)
                        val approved = approval(call, planned)
                        host.contacts(if (changed) "联系人乙" else "联系人甲", above = ABOVE)
                        val verdict =
                            judged(call, approved.copy(screen = port.snapshot(SnapshotOptions(detail = detail))))
                        when {
                            verdict == Verdict.Allow -> "allow"
                            verdict == Verdict.Confirm(approved.approved!!) -> "ask"
                            else -> verdict.toString()
                        }
                    }
                }
            assertEquals(listOf("ask", "allow", "ask", "allow"), asked)
        }
}
