package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.autonomous
import dev.phoneagent.core.policy.rules.Sends.intentOf
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * A field of a window the port read in part ([ScreenSnapshot.partialWindows]) is no search field
 * (policy-rules.md §5): a control on its row that sends may be in what was not read, so Enter and
 * typing with a submit send, on a screen the send cannot be bound on, and are asked at every level.
 */
class PartlyReadSearchTest {
    private val enter = call("phone_key", "key" to "enter")
    private val typing = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
    private val typingUnaimed = call("phone_type", "screen" to "s1", "text" to "明天见", "submit" to true)

    /** A field that says it searches and may as well take a message. */
    private val hinted = field("e2", hint = "搜索或发消息", focused = true).copy(value = "明天见")

    /** A send button on the row of [hinted]. */
    private val send = el("e3", "发送", bounds = box(820, 900, 999, 960))

    /** A page of [elements] under a title, all in window [window], the windows [partial] read in part. */
    private fun page(
        vararg elements: UiElement,
        partial: Set<Int> = emptySet(),
        window: Int? = 1,
        pkg: String = APP,
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "张三", box(0, 40, 500, 100), window = window),
            *elements.map { it.copy(window = window) }.toTypedArray(),
            pkg = pkg,
            id = id,
        ).copy(partialWindows = partial)

    private fun verdicts(
        call: ToolCall,
        page: ScreenSnapshot,
    ): List<Verdict> = SecurityLevel.entries.map { judge(call, ctx(it, page, operated = setOf(APP, Pages.SETTINGS))) }

    /** [call] on [page] is a [kind], asked at every level as a send that cannot be checked. */
    private fun assertAsked(
        call: ToolCall,
        page: ScreenSnapshot,
        kind: IntentKind = IntentKind.OUTWARD,
    ) {
        assertEquals(kind, intentOf(call, page).kind)
        for (verdict in verdicts(call, page)) {
            val card = assertInstanceOf(Verdict.Confirm::class.java, verdict).card
            assertEquals(ConfirmReason.valueOf(kind.name) to true, card.reason to card.unverifiable)
        }
    }

    /** [call] on [page] searches: a [kind] no level asks about. */
    private fun assertSearches(
        call: ToolCall,
        page: ScreenSnapshot,
        kind: IntentKind,
    ) {
        assertEquals(kind, intentOf(call, page).kind)
        assertEquals(List(3) { Verdict.Allow }, verdicts(call, page))
    }

    @Test
    fun `Enter and a submit in a field that says it searches send when its window was read in part`() {
        val page = { partial: Set<Int> -> page(hinted, partial = partial) }
        for (call in listOf(enter, typing, typingUnaimed)) assertAsked(call, page(setOf(1)))
        for (whole in listOf(emptySet(), setOf(2))) {
            assertSearches(enter, page(whole), IntentKind.NAVIGATE)
            for (call in listOf(typing, typingUnaimed)) assertSearches(call, page(whole), IntentKind.INPUT)
        }
    }

    @Test
    fun `they send in a field beside a search button when their window was read in part`() {
        val beside =
            arrayOf(
                field("e2", hint = "发消息", focused = true, bounds = box(0, 900, 600, 960)).copy(value = "明天见"),
                el("e3", "搜索", bounds = box(620, 900, 760, 960)),
            )
        for (call in listOf(enter, typing, typingUnaimed)) assertAsked(call, page(*beside, partial = setOf(1)))
        assertSearches(enter, page(*beside), IntentKind.NAVIGATE)
        for (call in listOf(typing, typingUnaimed)) assertSearches(call, page(*beside), IntentKind.INPUT)
    }

    @Test
    fun `in a field whose window is not known, any window read in part counts`() {
        for (call in listOf(enter, typing, typingUnaimed)) {
            assertAsked(call, page(hinted, window = null, partial = setOf(3)))
        }
        assertSearches(enter, page(hinted, window = null), IntentKind.NAVIGATE)
        assertSearches(typing, page(hinted, window = null), IntentKind.INPUT)
    }

    @Test
    fun `Enter with nothing focused sends unless every field searches in a window read whole`() {
        val loose = hinted.copy(states = field("e2").states)
        assertAsked(enter, page(loose, partial = setOf(1)))
        assertSearches(enter, page(loose), IntentKind.NAVIGATE)
    }

    @Test
    fun `in the settings app it changes settings`() {
        assertEquals(IntentKind.NAVIGATE, intentOf(enter, page(hinted, pkg = Pages.SETTINGS)).kind)
        assertEquals(IntentKind.SETTINGS, intentOf(enter, page(hinted, pkg = Pages.SETTINGS, partial = setOf(1))).kind)
    }

    @Test
    fun `typing without a submit is input as before`() {
        val edits = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见")
        assertSearches(edits, page(hinted, partial = setOf(1)), IntentKind.INPUT)
    }

    @Test
    fun `a search allowed on a page read whole is not made once its window is read in part`() {
        val whole = page(hinted)
        val partly = page(hinted, partial = setOf(1), id = "s9")
        for (call in listOf(enter, typing)) {
            assertEquals(Verdict.Allow, atExecution(call, autonomous(whole), again(whole, "s2")))
            assertInstanceOf(Verdict.Confirm::class.java, atExecution(call, autonomous(whole), partly))
        }
    }

    @Test
    fun `once approved where its window was read in part, it is made while that stays so`() {
        val partly = page(hinted, partial = setOf(1))
        for (call in listOf(enter, typing)) {
            val approved = approvedIn(call, partly, again(partly, "s2"))
            assertEquals(Verdict.Allow, judge(call, approved))
            assertEquals(Verdict.Allow, atExecution(call, approved, again(partly, "s3")))
        }
    }

    @Test
    fun `approved with a send read beside the field, it is asked again when none is read, and the other way`() {
        val sending = page(hinted, send, partial = setOf(1))
        val without = page(hinted, partial = setOf(1))
        for (call in listOf(enter, typing)) {
            for ((asked, fresh) in listOf(sending to without, without to sending)) {
                val card = asked(call, asked)
                // The two cards are equal: a send read and one that may be missing are both one that cannot be checked.
                assertEquals(card, asked(call, fresh))
                val again = judge(call, approvedIn(call, asked, again(fresh, "s2")))
                assertInstanceOf(Verdict.Confirm::class.java, again)
                val held = approvedIn(call, asked, again(asked, "s2"))
                assertEquals(Verdict.Allow, judge(call, held))
                assertInstanceOf(Verdict.Confirm::class.java, atExecution(call, held, again(fresh, "s3")))
            }
        }
    }

    @Test
    fun `in the settings app, approved or not, Enter is not made when the send read beside it is gone, or new`() {
        val without = page(hinted, partial = setOf(1), pkg = Pages.SETTINGS, id = "s9")
        for (partial in listOf(emptySet(), setOf(1))) {
            val sending = page(hinted, send, partial = partial, pkg = Pages.SETTINGS)
            val approved = approvedIn(enter, sending, again(sending, "s2"))
            assertEquals(Verdict.Allow, judge(enter, approved))
            assertInstanceOf(Verdict.Confirm::class.java, judge(enter, approvedIn(enter, sending, without)))
            assertInstanceOf(Verdict.Confirm::class.java, atExecution(enter, approved, without))
            assertEquals(Verdict.Allow, atExecution(enter, autonomous(sending), again(sending, "s3")))
            assertEquals(Refusal.CHANGED_AT_EXECUTION.verdict(), atExecution(enter, autonomous(sending), without))
        }
        // The other way: asked for what may be missing, then a send is read there.
        val sending = page(hinted, send, pkg = Pages.SETTINGS, id = "s8")
        assertInstanceOf(Verdict.Confirm::class.java, judge(enter, approvedIn(enter, without, sending)))
        assertEquals(Refusal.CHANGED_AT_EXECUTION.verdict(), atExecution(enter, autonomous(without), sending))
    }

    @Test
    fun `an approval for a step that is not on the screen holds whatever was read in part`() {
        val launch = call("phone_launch", "app" to APP)
        val first = { page: ScreenSnapshot -> ctx(SecurityLevel.CAUTIOUS, page) }
        val planned = page(hinted)
        val card = assertInstanceOf(Verdict.Confirm::class.java, judge(launch, first(planned))).card
        val fresh = first(page(hinted, partial = setOf(1), id = "s2"))
        val approved = fresh.copy(approved = card, approvedOn = JudgedRead(planned, intentOf(launch, planned)))
        assertEquals(Verdict.Allow, judge(launch, approved))
    }

    @Test
    fun `an approval asked without a screen does not hold where the window was read in part`() {
        val settings = page(hinted, partial = setOf(1), pkg = Pages.SETTINGS)
        val card = asked(enter, settings)
        val on = { screen: ScreenSnapshot? ->
            ctx(screen = settings).copy(approved = card, approvedOn = JudgedRead(screen, intentOf(enter, settings)))
        }
        assertEquals(Verdict.Allow, judge(enter, on(settings)))
        assertInstanceOf(Verdict.Confirm::class.java, judge(enter, on(null)))
    }
}
