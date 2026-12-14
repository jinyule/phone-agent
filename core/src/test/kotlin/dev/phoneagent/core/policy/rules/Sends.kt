package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.policy.ActionIntent
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rejudge
import dev.phoneagent.core.policy.rules.Fx.APP
import dev.phoneagent.core.policy.rules.Fx.box
import dev.phoneagent.core.policy.rules.Fx.ctx
import dev.phoneagent.core.policy.rules.Fx.el
import dev.phoneagent.core.policy.rules.Fx.field
import dev.phoneagent.core.policy.rules.Fx.screen
import dev.phoneagent.core.policy.rules.Fx.text
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import org.junit.jupiter.api.Assertions.assertInstanceOf

/**
 * A send judged on the three paths that compare it with the screen it was allowed or approved on
 * (policy-rules.md §6.5): at execution without an approval ([atExecution] in [autonomous]), at
 * execution with one ([approvedIn] then [atExecution]), and on the re-check after approval
 * ([approvedIn], judged with [judge]); and the pages these tests send on.
 */
internal object Sends {
    val policy = Fx.rules()

    fun intentOf(
        call: ToolCall,
        screen: ScreenSnapshot?,
    ): ActionIntent = policy.resolver.resolve(call, RiskClass.WRITE, screen)

    fun judge(
        call: ToolCall,
        context: PolicyContext,
    ): Verdict = policy.engine.evaluate(call, intentOf(call, context.screen), context)

    /** The card [call] planned on [screen] in [level] asks for. */
    fun asked(
        call: ToolCall,
        screen: ScreenSnapshot,
        level: SecurityLevel = SecurityLevel.STANDARD,
    ): ConfirmCard {
        val verdict = judge(call, ctx(level, screen, operated = setOf(APP)))
        return assertInstanceOf(Verdict.Confirm::class.java, verdict).card
    }

    /** The re-check of [call] on [fresh], once the user approved the card it asked for on [planned]. */
    fun approvedIn(
        call: ToolCall,
        planned: ScreenSnapshot,
        fresh: ScreenSnapshot,
        level: SecurityLevel = SecurityLevel.STANDARD,
    ): PolicyContext =
        ctx(level, fresh, operated = setOf(APP))
            .copy(approved = asked(call, planned, level), approvedOn = JudgedRead(planned, intentOf(call, planned)))

    /** A call allowed without an approval on [screen], in 自主. */
    fun autonomous(screen: ScreenSnapshot): PolicyContext = ctx(SecurityLevel.AUTONOMOUS, screen, operated = setOf(APP))

    /** [call], allowed in [allowedIn], judged again on the port's [read]. */
    fun atExecution(
        call: ToolCall,
        allowedIn: PolicyContext,
        read: ScreenSnapshot,
        match: TouchMatch = TouchMatch.EXACT,
    ): Verdict = rejudge(call, RiskClass.WRITE, read, match, allowedIn, policy.resolver, policy.engine).verdict

    /** [screen] read again: the same content under the snapshot id [id]. */
    fun again(
        screen: ScreenSnapshot,
        id: String,
    ): ScreenSnapshot = screen.copy(id = SnapshotId(id), fingerprint = "fp-$id")

    /** A chat with [to]: its title, the focused draft field holding [draft] and the send button e1. */
    fun chat(
        draft: String,
        id: String = "s1",
        to: String = "张三",
        vararg more: UiElement,
    ): ScreenSnapshot =
        screen(
            text("t1", to, box(0, 40, 500, 100)),
            *more,
            field("e2", hint = "发消息", focused = true).copy(value = draft),
            el("e1", "发送", bounds = box(820, 900, 999, 960)),
            id = id,
        )

    /** A form laid out as one list (l1): the [recipient] row, the draft field and the send button, all rows of it. */
    fun form(
        recipient: String,
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "批量消息", box(0, 40, 500, 100)),
            list("l1"),
            text("t2", recipient, box(0, 200, 999, 260), parent = "l1"),
            field("e2", hint = "发消息", focused = true, bounds = box(0, 600, 999, 660))
                .copy(value = "同一份测试草稿", parent = ElementRef("l1")),
            el("e1", "发送", bounds = box(820, 800, 999, 860)).copy(parent = ElementRef("l1")),
            id = id,
        )

    /** A new message with a recipient field (e3, holding [recipient]) above the draft field. */
    fun addressed(
        recipient: String,
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "新消息", box(0, 40, 500, 100)),
            field("e3", hint = "收件人", bounds = box(0, 150, 999, 210)).copy(value = recipient),
            field("e2", hint = "发消息", focused = true).copy(value = "同一份测试草稿"),
            el("e1", "发送", bounds = box(820, 900, 999, 960)),
            id = id,
        )

    /** Changing a password: the focused new-password field (hint [hint]) and 提交 (e1), which sends. */
    fun password(
        hint: String = "新密码",
        id: String = "s1",
    ): ScreenSnapshot =
        screen(
            text("t1", "修改密码", box(0, 40, 500, 100)),
            field("e3", hint = hint, secret = true, focused = true, bounds = box(0, 500, 800, 560)),
            el("e1", "提交", bounds = box(100, 700, 900, 760)),
            id = id,
        )

    /** A scrollable list. */
    fun list(
        ref: String,
        bounds: Bounds = box(0, 150, 999, 999),
    ): UiElement = el(ref, null, ElementRole.LIST, bounds, setOf(ElementState.SCROLLABLE))
}
