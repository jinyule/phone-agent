package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.policy.rules.Sends.again
import dev.phoneagent.core.policy.rules.Sends.approvedIn
import dev.phoneagent.core.policy.rules.Sends.asked
import dev.phoneagent.core.policy.rules.Sends.atExecution
import dev.phoneagent.core.policy.rules.Sends.judge
import dev.phoneagent.core.ports.CutText
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A send on two screens it cannot be bound on, its card approved (policy-rules.md §6.5): besides
 * the cards, the headings of its window and of those under it are compared as they are read. A
 * card writes a text once and joins the headings by " · ", so other headings can make an equal card.
 */
class UnboundHeadingsTest {
    private val send = tap("e1")

    /**
     * A dialog headed [dialog] (window 4, read in part: the send cannot be bound) over a sheet
     * headed [sheet] (window 3) over the chat headed [chat] (window 2) over another app headed
     * [app] (window 1); `null`: no such text. The refs of all but the send end in the
     * number of [id]: every page numbers them anew.
     */
    private fun page(
        id: String,
        dialog: String,
        chat: String?,
        app: String? = null,
        sheet: String? = null,
    ): ScreenSnapshot {
        val n = id.drop(1)
        return screen(
            *listOfNotNull(
                text("t4$n", dialog, box(550, 400, 950, 440), window = 4),
                el("e1", "发送", bounds = box(750, 560, 950, 620)).copy(window = 4),
                sheet?.let { text("t3$n", it, box(0, 60, 999, 100), window = 3) },
                chat?.let { text("t2$n", it, box(500, 40, 999, 100), window = 2) },
                field("e2$n", hint = "发消息", focused = true)
                    .copy(value = "明天见", window = 2, bounds = box(500, 900, 900, 960)),
                app?.let { text("t1$n", it, box(0, 40, 499, 100), window = 1) },
            ).toTypedArray(),
            id = id,
        ).copy(partialWindows = setOf(4))
    }

    /**
     * This page with its draft field not focused, so that it is only taken for the draft field, read
     * as [quality] says, the windows [partial] read in part.
     */
    private fun ScreenSnapshot.unfocused(
        quality: TreeQuality = TreeQuality.GOOD,
        partial: Set<Int> = emptySet(),
    ): ScreenSnapshot =
        copy(
            elements = elements.map { it.copy(states = it.states - ElementState.FOCUSED) },
            quality = quality,
            partialWindows = partial,
        )

    /** This page under a banner saying [banner] (window 5). */
    private fun ScreenSnapshot.under(banner: String): ScreenSnapshot =
        copy(elements = listOf(text("t5", banner, box(0, 10, 999, 40), window = 5)) + elements)

    /**
     * The verdicts on [fresh] once the card asked on [planned] is approved: the re-check, and at
     * execution after a re-check on a screen like [planned].
     */
    private fun approved(
        planned: ScreenSnapshot,
        fresh: ScreenSnapshot,
        call: ToolCall = send,
    ): Pair<Verdict, Verdict> {
        assertTrue(asked(call, planned).unverifiable)
        val rechecked = approvedIn(call, planned, again(planned, "s8"))
        assertEquals(Verdict.Allow, judge(call, rechecked))
        return judge(call, approvedIn(call, planned, fresh)) to atExecution(call, rechecked, fresh)
    }

    /** The cards of [planned] and [fresh] are equal, titled [title], and the send ([call]) is asked again. */
    private fun assertAskedAgain(
        title: String,
        planned: ScreenSnapshot,
        fresh: ScreenSnapshot,
        call: ToolCall = send,
    ) {
        val card = asked(call, planned)
        assertEquals(title, card.target)
        assertEquals(card, asked(call, fresh.copy(id = planned.id)))
        val (recheck, execution) = approved(planned, fresh, call)
        assertInstanceOf(Verdict.Confirm::class.java, recheck)
        assertInstanceOf(Verdict.Confirm::class.java, execution)
    }

    @Test
    fun `the chat under a dialog titled alike switches to the name the app under it shows`() =
        assertAskedAgain(
            "张三 · 李四",
            page("s1", dialog = "张三", chat = "张三", app = "李四"),
            page("s2", dialog = "张三", chat = "李四", app = "李四"),
        )

    @Test
    fun `the chat under a dialog titled alike and the app under it swap titles`() =
        assertAskedAgain(
            "张三 · 李四",
            page("s1", dialog = "张三", chat = "张三", app = "李四"),
            page("s2", dialog = "张三", chat = "李四", app = "张三"),
        )

    @Test
    fun `the title of the chat under a dialog titled alike goes`() =
        assertAskedAgain(
            "张三",
            page("s1", dialog = "张三", chat = "张三"),
            page("s2", dialog = "张三", chat = null),
        )

    @Test
    fun `the title of the chat under a sheet titled alike goes`() =
        assertAskedAgain(
            "确定发送吗？ · 张三",
            page("s1", dialog = "确定发送吗？", sheet = "张三", chat = "张三"),
            page("s2", dialog = "确定发送吗？", sheet = "张三", chat = null),
        )

    @Test
    fun `a chat titled with the joiner becomes a chat and an app that split its title`() =
        assertAskedAgain(
            "确定发送吗？ · 项目组 · 张三",
            page("s1", dialog = "确定发送吗？", chat = "项目组 · 张三"),
            page("s2", dialog = "确定发送吗？", chat = "项目组", app = "张三"),
        )

    @Test
    fun `the chat's title changes only past where the port cut it`() {
        val cut = { id: String, digest: String ->
            page(id, dialog = "确定发送吗？", chat = "张三").copy(
                cut =
                    mapOf(ElementRef("t2${id.drop(1)}") to CutText(name = digest)),
            )
        }
        assertAskedAgain("确定发送吗？ · 张三", cut("s1", "d1"), cut("s2", "d2"))
        assertEquals(Verdict.Allow to Verdict.Allow, approved(cut("s1", "d1"), cut("s2", "d1")))
    }

    @Test
    fun `with the same headings, numbered anew or under another banner, the approved send is made`() {
        val same = { id: String, banner: String ->
            page(id, dialog = "张三", sheet = "分享到", chat = "张三", app = "李四").under(banner)
        }
        val planned = same("s1", "新消息通知")
        assertEquals("张三 · 分享到 · 李四", asked(send, planned).target)
        assertEquals(Verdict.Allow to Verdict.Allow, approved(planned, same("s2", "新消息通知")))
        assertEquals(Verdict.Allow to Verdict.Allow, approved(planned, same("s2", "王五：在吗")))
    }

    @Test
    fun `on a tree not read well, with only a guessed draft field, the headings are compared too`() {
        val sparse = { id: String, chat: String ->
            page(id, dialog = "张三", chat = chat, app = "李四").unfocused(TreeQuality.SPARSE)
        }
        assertAskedAgain("张三 · 李四", sparse("s1", "张三"), sparse("s2", "李四"))
        assertEquals(Verdict.Allow to Verdict.Allow, approved(sparse("s1", "张三"), sparse("s2", "张三")))
    }

    @Test
    fun `with only a guessed draft field in a chat read in part under a dialog, the headings are compared too`() {
        val partly = { id: String, chat: String ->
            page(id, dialog = "张三", chat = chat, app = "李四").unfocused(partial = setOf(2))
        }
        assertAskedAgain("张三 · 李四", partly("s1", "张三"), partly("s2", "李四"))
        assertEquals(Verdict.Allow to Verdict.Allow, approved(partly("s1", "张三"), partly("s2", "张三")))
    }

    @Test
    fun `without window ids on a tree not read well, the screen's heading is compared too`() {
        // Only the screen's first heading is on the card: the same text, cut, stands for two chats.
        val loose = { id: String, digest: String ->
            val read = page(id, dialog = "确定发送吗？", chat = "张三").unfocused(TreeQuality.SPARSE)
            read.copy(
                elements = read.elements.map { it.copy(window = null) },
                cut = mapOf(ElementRef("t2${id.drop(1)}") to CutText(name = digest)),
            )
        }
        assertAskedAgain("张三", loose("s1", "d1"), loose("s2", "d2"))
        assertEquals(Verdict.Allow to Verdict.Allow, approved(loose("s1", "d1"), loose("s2", "d1")))
    }

    @Test
    fun `typing with a submit into a field of a chat read in part compares the headings too`() {
        val typing = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "明天见", "submit" to true)
        // The field keeps its ref: a call by ref whose element is numbered anew is asked again anyway.
        val chat = { id: String, title: String, app: String? ->
            val read = page(id, dialog = "确定发送吗？", chat = title, app = app)
            val kept = { e: UiElement -> if (e.role == ElementRole.INPUT) e.copy(ref = ElementRef("e2")) else e }
            read.copy(elements = read.elements.map(kept), partialWindows = setOf(2))
        }
        assertAskedAgain("项目组 · 张三", chat("s1", "项目组 · 张三", null), chat("s2", "项目组", "张三"), typing)
        val same = approved(chat("s1", "项目组", "张三"), chat("s2", "项目组", "张三"), typing)
        assertEquals(Verdict.Allow to Verdict.Allow, same)
    }
}
