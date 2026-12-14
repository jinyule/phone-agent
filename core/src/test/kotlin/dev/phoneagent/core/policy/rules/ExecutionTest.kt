package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.ExecutionRead
import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.Rejudgment
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.SecurityLevel.AUTONOMOUS
import dev.phoneagent.core.policy.SecurityLevel.CAUTIOUS
import dev.phoneagent.core.policy.SecurityLevel.STANDARD
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rejudge
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.call
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test

/**
 * A call judged again on the port's read just before it is made (policy-rules.md §6.5,
 * [rejudge]): the screen it names is not checked against that read; it runs only on Allow, and a
 * risky kind the level lets through without an approval only as it was allowed.
 */
class ExecutionTest {
    private val policy = Fx.rules()

    /** Where each card [first] asked for was asked for: its screen and the call's intent there. */
    private val askedOn = HashMap<ConfirmCard, JudgedRead>()

    /**
     * [call] judged first on [allowedOn] in [level] (with [approved], approved where [first] asked
     * for it): the context of that verdict.
     */
    private fun allowedIn(
        allowedOn: ScreenSnapshot,
        level: SecurityLevel = STANDARD,
        approved: ConfirmCard? = null,
    ): PolicyContext =
        ctx(level, allowedOn, operated = setOf(APP)).copy(approved = approved, approvedOn = askedOn[approved])

    private fun first(
        call: ToolCall,
        context: PolicyContext,
        risk: RiskClass = RiskClass.WRITE,
    ): Verdict {
        val intent = policy.resolver.resolve(call, risk, context.screen)
        return policy.engine.evaluate(call, intent, context).also { verdict ->
            if (verdict is Verdict.Confirm) askedOn[verdict.card] = JudgedRead(context.screen, intent)
        }
    }

    private fun again(
        call: ToolCall,
        read: ScreenSnapshot,
        context: PolicyContext,
        match: TouchMatch = TouchMatch.EXACT,
        risk: RiskClass = RiskClass.WRITE,
    ): Rejudgment = rejudge(call, risk, read, match, context, policy.resolver, policy.engine)

    private fun chat(
        draft: String,
        id: String,
        to: String = "张三",
    ): ScreenSnapshot =
        screen(
            text("t1", to, box(0, 40, 500, 100)),
            field("e2", hint = "发消息", focused = true).copy(value = draft),
            el("e1", "发送", bounds = box(820, 900, 999, 960)),
            id = id,
        )

    private fun page(
        label: String,
        id: String,
    ): ScreenSnapshot =
        screen(text("t1", "订单", box(0, 40, 500, 100)), el("e1", label, bounds = box(600, 900, 999, 960)), id = id)

    @Test
    fun `the read is judged without checking the screen the call names against it`() {
        val tap = tap("e1")
        val context = allowedIn(page("查看详情", "s1"))
        assertEquals(Verdict.Allow, first(tap, context))
        val read = page("查看详情", "s2")

        val judged = again(tap, read, context)

        assertEquals(Verdict.Allow, judged.verdict)
        assertEquals(IntentKind.NAVIGATE, judged.intent.kind)
        // The control: judged on that read as a call planned now, it is stale.
        assertEquals(Refusal.STALE_SCREEN.verdict(), first(tap, context.copy(screen = read)))
    }

    @Test
    fun `what the read asks for now is what the call gets`() {
        val tap = tap("e1")
        val context = allowedIn(page("查看详情", "s1"))

        val judged = again(tap, page("立即支付 ¥128.00", "s2"), context)

        assertEquals(IntentKind.SPEND, judged.intent.kind)
        assertEquals(ConfirmReason.SPEND, assertInstanceOf(Verdict.Confirm::class.java, judged.verdict).card.reason)
    }

    @Test
    fun `an approved call runs only with the card that was approved`() {
        val tap = tap("e1")
        val card = assertInstanceOf(Verdict.Confirm::class.java, first(tap, allowedIn(chat("明天见", "s1")))).card
        val context = allowedIn(chat("明天见", "s2"), approved = card)
        assertEquals(Verdict.Allow, first(tap, context))

        assertEquals(Verdict.Allow, again(tap, chat("明天见", "s3"), context).verdict)
        val other = again(tap, chat("转我1000", "s3"), context).verdict
        assertEquals("转我1000", assertInstanceOf(Verdict.Confirm::class.java, other).card.content)
    }

    @Test
    fun `an approval holds only for the recipient it was given for`() {
        val tap = tap("e1")
        val card = assertInstanceOf(Verdict.Confirm::class.java, first(tap, allowedIn(chat("明天见", "s1")))).card
        val context = allowedIn(chat("明天见", "s2"), approved = card)
        assertEquals(Verdict.Allow, first(tap, context))

        val other = again(tap, chat("明天见", "s3", to = "李四"), context).verdict

        assertEquals("张三", card.target)
        assertEquals(card.copy(target = "李四"), assertInstanceOf(Verdict.Confirm::class.java, other).card)
        assertEquals(Verdict.Allow, again(tap, chat("明天见", "s3"), context).verdict)
    }

    @Test
    fun `a page refused outright is refused on the read the call is made on`() {
        val tap = tap("e1")
        val settings = { activity: String, id: String ->
            screen(el("e1", "查看详情"), pkg = Pages.SETTINGS, id = id).copy(activity = activity)
        }
        val context = allowedIn(settings("com.android.settings.SubSettings", "s1"), AUTONOMOUS)
        assertEquals(Verdict.Allow, first(tap, context))

        val sensitive = again(tap, settings("com.android.settings.AccessibilitySettings", "s2"), context)

        assertEquals(Refusal.SENSITIVE_SETTINGS.verdict(), sensitive.verdict)
        assertEquals(Verdict.Allow, again(tap, settings("com.android.settings.SubSettings", "s2"), context).verdict)
    }

    @Test
    fun `a send the level lets through runs only with the card it was allowed with`() {
        val tap = tap("e1")
        val context = allowedIn(chat("明天见", "s1"), AUTONOMOUS)
        assertEquals(Verdict.Allow, first(tap, context))

        assertEquals(Verdict.Allow, again(tap, chat("明天见", "s2"), context).verdict)
        assertEquals(Refusal.CHANGED_AT_EXECUTION.verdict(), again(tap, chat("转我1000", "s2"), context).verdict)
    }

    @Test
    fun `a risky kind the level lets through runs only as the kind it was allowed as`() {
        val tap = tap("e1")
        val cells =
            listOf(
                "delete, unchanged" to ("删除" to "删除"),
                "delete, now sends" to ("删除" to "发送"),
                "navigation, now deletes" to ("查看详情" to "删除"),
                "delete, now navigates" to ("删除" to "查看详情"),
                "navigation, unchanged" to ("查看详情" to "查看详情"),
            ).associate { (name, labels) ->
                val context = allowedIn(page(labels.first, "s1"), AUTONOMOUS)
                assertEquals(Verdict.Allow, first(tap, context), name)
                name to again(tap, page(labels.second, "s2"), context).verdict
            }

        val refused = Refusal.CHANGED_AT_EXECUTION.verdict()
        assertEquals(
            mapOf(
                "delete, unchanged" to Verdict.Allow,
                "delete, now sends" to refused,
                "navigation, now deletes" to refused,
                "delete, now navigates" to refused,
                "navigation, unchanged" to Verdict.Allow,
            ),
            cells,
        )
    }

    @Test
    fun `a dialog's button the level lets through runs only as the kind it was allowed as, though its card is alike`() {
        val tap = tap("e1")
        val dialog = { message: String, id: String ->
            screen(
                text("t1", message, box(100, 800, 900, 860)),
                el("e1", "确定", bounds = box(600, 900, 999, 960)),
                id = id,
            )
        }
        val context = allowedIn(dialog("删除这条消息？", "s1"), AUTONOMOUS)
        assertEquals(Verdict.Allow, first(tap, context))
        val judged = again(tap, dialog("转发给张三？", "s2"), context)

        assertEquals(IntentKind.OUTWARD, judged.intent.kind)
        assertEquals(Refusal.CHANGED_AT_EXECUTION.verdict(), judged.verdict)
    }

    @Test
    fun `what the call was allowed on goes into the context`() {
        val tap = tap("e1")
        val allowedOn = page("删除", "s1")
        val seen = ArrayList<PolicyContext>()
        val read = page("删除", "s2")

        rejudge(
            tap,
            RiskClass.WRITE,
            read,
            TouchMatch.DIGITS_ONLY,
            allowedIn(allowedOn),
            policy.resolver,
        ) { _, _, ctx ->
            seen += ctx
            Verdict.Allow
        }

        val intent = policy.resolver.resolve(tap, RiskClass.WRITE, allowedOn)
        assertEquals(
            listOf(
                allowedIn(
                    allowedOn,
                ).copy(screen = read, execution = ExecutionRead(allowedOn, intent, TouchMatch.DIGITS_ONLY)),
            ),
            seen,
        )
    }

    @Test
    fun `a touch found only with digits left out runs only as a plain read or navigation, not as typing`() {
        val tap = tap("e1")
        val refused = Refusal.CHANGED_DIGITS.verdict()
        val loose = { read: ScreenSnapshot, context: PolicyContext ->
            assertEquals(Verdict.Allow, first(tap, context))
            again(tap, read, context, TouchMatch.DIGITS_ONLY).verdict
        }
        val type = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "你好")
        val typing = allowedIn(chat("", "s1"), AUTONOMOUS)
        assertEquals(Verdict.Allow, first(type, typing))
        val look = call("phone_observe")
        val looking = allowedIn(page("查看详情", "s1"))
        assertEquals(Verdict.Allow, first(look, looking, RiskClass.READ))
        val read = { match: TouchMatch -> again(look, page("查看详情", "s2"), looking, match, RiskClass.READ) }
        val navigation = allowedIn(page("查看详情", "s1"))
        val deletion = allowedIn(page("删除", "s1"), AUTONOMOUS)
        val card =
            assertInstanceOf(
                Verdict.Confirm::class.java,
                first(tap, allowedIn(page("查看详情", "s1"), CAUTIOUS).copy(operatedPackages = emptySet())),
            ).card
        val approved = allowedIn(page("查看详情", "s1"), CAUTIOUS, card).copy(operatedPackages = emptySet())

        val cells =
            mapOf(
                "plain navigation" to loose(page("查看详情", "s2"), navigation),
                "navigation, exact" to again(tap, page("查看详情", "s2"), navigation).verdict,
                "plain navigation that now pays" to loose(page("立即支付 ¥128.00", "s2"), navigation),
                "deletion the level lets through" to loose(page("删除", "s2"), deletion),
                "deletion, exact" to again(tap, page("删除", "s2"), deletion).verdict,
                "approved navigation" to loose(page("查看详情", "s2"), approved),
                "approved navigation, exact" to again(tap, page("查看详情", "s2"), approved).verdict,
                "typing the level lets through" to again(type, chat("", "s2"), typing, TouchMatch.DIGITS_ONLY).verdict,
                "typing, exact" to again(type, chat("", "s2"), typing).verdict,
                "plain read" to read(TouchMatch.DIGITS_ONLY).verdict,
                "plain read, exact" to read(TouchMatch.EXACT).verdict,
            )

        assertEquals(
            mapOf(
                "plain navigation" to Verdict.Allow,
                "navigation, exact" to Verdict.Allow,
                "plain navigation that now pays" to refused,
                "deletion the level lets through" to refused,
                "deletion, exact" to Verdict.Allow,
                "approved navigation" to refused,
                "approved navigation, exact" to Verdict.Allow,
                "typing the level lets through" to refused,
                "typing, exact" to Verdict.Allow,
                "plain read" to Verdict.Allow,
                "plain read, exact" to Verdict.Allow,
            ),
            cells,
        )
        assertEquals(
            IntentKind.INPUT to IntentKind.READ,
            again(type, chat("", "s2"), typing).intent.kind to read(TouchMatch.EXACT).intent.kind,
        )
    }

    @Test
    fun `typing the level lets through is not bound to a card`() {
        val type = call("phone_type", "screen" to "s1", "ref" to "e2", "text" to "你好")
        val context = allowedIn(chat("", "s1"), AUTONOMOUS)
        assertEquals(Verdict.Allow, first(type, context))

        assertEquals(Verdict.Allow, again(type, chat("早上好", "s2"), context).verdict)
    }
}
