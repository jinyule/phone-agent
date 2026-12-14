package dev.phoneagent.core.policy.rules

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
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.intentOf
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

/**
 * The re-check of a call by ref whose element the fresh screen S' numbers anew (policy-rules.md
 * §6.3): the screen port gives every element of a window outside its lists a new ref once a label
 * there changes (the status under a chat's title), so the ref the call names is not on S' and the
 * user is asked again. The card says what the call would act on there, found by pairing the
 * element the ref named where the card was asked; it says the send cannot be checked when nothing
 * pairs. The verdict stays what it was: asked again, never let through.
 */
class RenumberedRecheckTest {
    private val send = tap("e1")

    /** A chat with 张三 in window 1 whose status says [status], the draft [draft] and the send button [ref]. */
    private fun chat(
        status: String,
        ref: String,
        id: String,
        draft: String = "明天见",
        vararg more: UiElement,
    ): ScreenSnapshot =
        screen(
            text("t1", "张三", box(0, 40, 500, 100), window = 1),
            text("t3", status, box(0, 100, 500, 130), window = 1),
            field("e2", hint = "发消息", focused = true).copy(value = draft, window = 1),
            el(ref, "发送", bounds = box(820, 900, 999, 960)).copy(window = 1),
            *more,
            id = id,
        )

    private fun card(verdict: Verdict): ConfirmCard = assertInstanceOf(Verdict.Confirm::class.java, verdict).card

    /** [screen] with the elements [refs] names numbered anew. */
    private fun renamed(
        screen: ScreenSnapshot,
        vararg refs: Pair<String, String>,
    ): ScreenSnapshot {
        val anew = refs.associate { (old, new) -> ElementRef(old) to ElementRef(new) }
        return screen.copy(elements = screen.elements.map { it.copy(ref = anew[it.ref] ?: it.ref) })
    }

    @Test
    fun `a send whose button was numbered anew is asked again naming the recipient and the draft`() {
        val planned = chat("在线", "e1", "s1")
        val fresh = chat("正在输入…", "e9", "s2", draft = "改过的草稿")
        val again = card(judge(send, approvedIn(send, planned, fresh)))
        assertEquals("张三" to "改过的草稿", again.target to again.content)
        assertEquals(ConfirmReason.OUTWARD to false, again.reason to again.unverifiable)
    }

    @Test
    fun `a send whose button pairs with nothing on the fresh screen is asked again marked unverifiable`() {
        val planned = chat("在线", "e1", "s1")
        // Two buttons that say 发送 where the bounds of neither are the old one's: which is meant cannot be told.
        val other = el("e8", "发送", bounds = box(820, 700, 999, 760)).copy(window = 1)
        val fresh =
            chat("正在输入…", "e9", "s2", "明天见", other).let { s ->
                s.copy(
                    elements =
                        s.elements.map {
                            if (it.ref ==
                                ElementRef("e9")
                            ) {
                                it.copy(bounds = box(820, 880, 999, 940))
                            } else {
                                it
                            }
                        },
                )
            }
        val again = card(judge(send, approvedIn(send, planned, fresh)))
        assertEquals(true, again.unverifiable)
        assertNull(again.target)
    }

    @Test
    fun `the card asked again with lets nothing through that was asked again before`() {
        val planned = chat("在线", "e1", "s1")
        val fresh = chat("正在输入…", "e9", "s2")
        val first = judge(send, approvedIn(send, planned, fresh))
        val again = card(first)
        // The card asked again says what the one approved said; the call still names a ref S' does not hold.
        assertEquals(asked(send, planned), again)
        val later = chat("正在输入…", "e9", "s3")
        val approvedAgain =
            ctx(SecurityLevel.STANDARD, later, operated = setOf(APP))
                .copy(approved = again, approvedOn = JudgedRead(fresh, intentOf(send, fresh)))
        // Approved there, it is asked again; S', where it was asked, did not hold the ref either, so
        // nothing is paired this time.
        assertEquals(null to null, card(judge(send, approvedAgain)).let { it.target to it.content })
        // In 自主 too, and with the app's sends already confirmed.
        val autonomous =
            ctx(SecurityLevel.AUTONOMOUS, later, operated = setOf(APP), outwardConfirmed = setOf(APP))
                .copy(approved = again, approvedOn = JudgedRead(fresh, intentOf(send, fresh)))
        assertInstanceOf(Verdict.Confirm::class.java, judge(send, autonomous))
    }

    @Test
    fun `typing by ref into a field numbered anew is asked again once the card asked again is approved`() {
        val type =
            call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "你好", "submit" to true, "append" to false)
        val planned = chat("在线", "e1", "s1")
        // S': an overlay's text first in the top band, the chat numbered anew under it.
        val banner = text("t9", "新消息通知", box(0, 10, 999, 30), window = 2)
        val under = renamed(chat("正在输入…", "e9", "s2"), "e2" to "e12")
        val fresh = under.copy(elements = listOf(banner) + under.elements)
        val again = card(judge(type, approvedIn(type, planned, fresh)))
        // S'': the overlay is gone.
        val later = renamed(chat("正在输入…", "e9", "s3"), "e2" to "e12")
        val approvedAgain =
            ctx(SecurityLevel.STANDARD, later, operated = setOf(APP))
                .copy(approved = again, approvedOn = JudgedRead(fresh, intentOf(type, fresh)))
        assertInstanceOf(Verdict.Confirm::class.java, judge(type, approvedAgain))
    }

    @Test
    fun `typing by ref approved on a screen without the ref is asked again on another without it, whatever the card`() {
        val planned = chat("在线", "e1", "s1")
        val fresh = renamed(chat("正在输入…", "e9", "s2"), "e2" to "e12")
        val later = renamed(chat("正在输入…", "e9", "s3"), "e2" to "e12")
        for (append in listOf(false, true)) {
            val type =
                call(
                    "phone_type",
                    "screen" to "s1",
                    "ref" to "e2",
                    "text" to "你好",
                    "submit" to true,
                    "append" to append,
                )
            val again = card(judge(type, approvedIn(type, planned, fresh)))
            val asked = JudgedRead(fresh, intentOf(type, fresh))
            val levels =
                listOf(
                    ctx(SecurityLevel.STANDARD, later, operated = setOf(APP)),
                    ctx(SecurityLevel.AUTONOMOUS, later, operated = setOf(APP), outwardConfirmed = setOf(APP)),
                )
            for (level in levels) {
                val verdict = judge(type, level.copy(approved = again, approvedOn = asked))
                assertInstanceOf(Verdict.Confirm::class.java, verdict, "append $append ${level.level}")
            }
        }
    }

    @Test
    fun `a first tap in an app by ref, approved on screens without the ref, is asked again each time`() {
        val planned = chat("在线", "e1", "s1")
        val screens = (2..4).map { renamed(chat("正在输入…", "e9", "s$it"), "e2" to "e12") }
        // 谨慎, nothing done in the app yet: each card approved is asked again on the next screen.
        var approved = card(judge(send, ctx(SecurityLevel.CAUTIOUS, planned)))
        var on = planned
        for (screen in screens) {
            val asked = JudgedRead(on, intentOf(send, on))
            val context = ctx(SecurityLevel.CAUTIOUS, screen).copy(approved = approved, approvedOn = asked)
            approved = card(judge(send, context))
            on = screen
        }
    }

    @Test
    fun `typing by ref into a field numbered anew shows what that field will hold`() {
        val type =
            call(
                "phone_type",
                "screen" to "s1",
                "ref" to "e2",
                "text" to " world",
                "append" to true,
                "submit" to true,
            )
        val planned = chat("在线", "e1", "s1", draft = "hello")
        val fresh =
            chat("正在输入…", "e9", "s2", draft = "hello").let { s ->
                s.copy(
                    elements =
                        s.elements.map {
                            if (it.ref ==
                                ElementRef("e2")
                            ) {
                                it.copy(ref = ElementRef("e12"))
                            } else {
                                it
                            }
                        },
                )
            }
        val again = card(judge(type, approvedIn(type, planned, fresh)))
        assertEquals("张三" to "hello world", again.target to again.content)
    }

    @Test
    fun `a call that sends nothing shows the control it would act on, and nothing when none pairs`() {
        val delete = { ref: String, id: String ->
            screen(
                text("t1", "相册", box(0, 40, 500, 100), window = 1),
                el(ref, "删除", bounds = box(0, 900, 300, 960)).copy(window = 1),
                id = id,
            )
        }
        val call = tap("e5")
        val renumbered = card(judge(call, approvedIn(call, delete("e5", "s1"), delete("e8", "s2"))))
        assertEquals(ConfirmReason.DELETE to "删除", renumbered.reason to renumbered.target)
        val gone = screen(text("t1", "相册", box(0, 40, 500, 100), window = 1), id = "s2")
        val unpaired = card(judge(call, approvedIn(call, delete("e5", "s1"), gone)))
        assertEquals(null to false, unpaired.target to unpaired.unverifiable)
    }

    @Test
    fun `a payment by ref numbered anew shows the control and the amount next to it`() {
        val checkout = { ref: String, id: String ->
            screen(
                text("t1", "实付 ¥20", box(0, 900, 400, 960), window = 1),
                el(ref, "去结算", bounds = box(600, 900, 999, 960)).copy(window = 1),
                id = id,
            )
        }
        val pay = tap("e1")
        val again = card(judge(pay, approvedIn(pay, checkout("e1", "s1"), checkout("e9", "s2"))))
        assertEquals(
            Triple(ConfirmReason.SPEND, "去结算", Money(2000, null)),
            Triple(again.reason, again.target, again.amount),
        )
    }

    @Test
    fun `scrolling by ref a picker numbered anew shows the picker`() {
        val picker = { ref: String, id: String ->
            screen(
                text("t1", "显示", box(0, 40, 500, 100), window = 1),
                el(
                    ref,
                    "亮度",
                    ElementRole.PICKER,
                    box(0, 300, 999, 500),
                    setOf(ElementState.SCROLLABLE),
                ).copy(window = 1),
                pkg = Pages.SETTINGS,
                id = id,
            )
        }
        val scroll = call("phone_scroll", "screen" to "s1", "ref" to "e4", "direction" to "down")
        val again = card(judge(scroll, approvedIn(scroll, picker("e4", "s1"), picker("e7", "s2"))))
        assertEquals(ConfirmReason.SETTINGS to "亮度", again.reason to again.target)
    }

    @Test
    fun `without the screen the card was asked on the card stays as built`() {
        val planned = chat("在线", "e1", "s1")
        val fresh = chat("正在输入…", "e9", "s2")
        val approved = asked(send, planned)
        val none = ctx(SecurityLevel.STANDARD, fresh, operated = setOf(APP)).copy(approved = approved)
        assertEquals(null to false, card(judge(send, none)).let { it.target to it.unverifiable })
        val blind = none.copy(approvedOn = JudgedRead(null, intentOf(send, planned)))
        assertEquals(null to false, card(judge(send, blind)).let { it.target to it.unverifiable })
        // Asked on a screen that did not hold the ref either: nothing to pair, and nothing sent there.
        val elsewhere = chat("在线", "e7", "s0")
        val unnamed = none.copy(approvedOn = JudgedRead(elsewhere, intentOf(send, elsewhere)))
        assertEquals(null to false, card(judge(send, unnamed)).let { it.target to it.unverifiable })
    }

    @Test
    fun `only a step on a planned screen by ref is rebuilt, and only with a screen`() {
        val cards = Cards(Reading(PolicyTuning()))
        val planned = chat("在线", "e1", "s1")
        val asked = JudgedRead(planned, intentOf(send, planned))
        val built = ConfirmCard(send.id, ConfirmReason.OUTWARD, send.reason)
        val tapped = Steps.parse(send)
        val intent = asked.intent
        val on = { screen: ScreenSnapshot? -> ctx(SecurityLevel.STANDARD, screen).copy(approvedOn = asked) }
        assertSame(built, cards.again(built, send, tapped, intent, on(null)))
        val enter = call("phone_key", "key" to "enter")
        val fresh = chat("正在输入…", "e9", "s2")
        assertSame(built, cards.again(built, enter, Steps.parse(enter), intent, on(fresh)))
        val byPoint = call("phone_tap", "screen" to "s1", "x" to 900, "y" to 930)
        assertSame(built, cards.again(built, byPoint, Steps.parse(byPoint), intent, on(fresh)))
        // The ref is on the fresh screen: the card is the one built there.
        assertSame(built, cards.again(built, send, tapped, intent, on(planned)))
    }

    @Test
    fun `only a step by ref whose element a screen does not hold has lost it`() {
        val cards = Cards(Reading(PolicyTuning()))
        val fresh = chat("正在输入…", "e9", "s2")
        assertEquals(true, cards.lost(Steps.parse(send), fresh))
        assertEquals(false, cards.lost(Steps.parse(tap("e9")), fresh))
        assertEquals(false, cards.lost(Steps.parse(send), null))
        assertEquals(false, cards.lost(Steps.parse(call("phone_tap", "screen" to "s1", "x" to 900, "y" to 930)), fresh))
        assertEquals(false, cards.lost(Steps.parse(call("phone_key", "key" to "enter")), fresh))
        assertEquals(false, cards.lost(Steps.parse(call("phone_launch", "app" to APP)), fresh))
    }

    @Test
    fun `an element pairs by window, role, resource id and name, its bounds deciding between equals`() {
        val old = el("e1", "发送", bounds = box(820, 900, 999, 960)).copy(window = 1, resourceId = "com.x:id/send")
        val moved = old.copy(ref = ElementRef("e9"), bounds = box(820, 880, 999, 940))
        assertEquals(ElementRef("e9"), Elements.paired(old, screen(moved))?.ref)
        assertNull(Elements.paired(old, screen(moved.copy(window = 2))))
        assertNull(Elements.paired(old, screen(moved.copy(role = ElementRole.TEXT))))
        assertNull(Elements.paired(old, screen(moved.copy(resourceId = "com.x:id/sent"))))
        assertNull(Elements.paired(old, screen(moved.copy(name = "发 送"))))
        // Two alike: the one where the old one was; neither there, or both, is none.
        val there = old.copy(ref = ElementRef("e10"))
        assertEquals(ElementRef("e10"), Elements.paired(old, screen(moved, there))?.ref)
        assertNull(Elements.paired(old, screen(moved, moved.copy(ref = ElementRef("e11")))))
        assertNull(Elements.paired(old, screen(there, there.copy(ref = ElementRef("e11")))))
    }
}
