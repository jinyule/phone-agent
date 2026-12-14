package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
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
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.TouchMatch
import dev.phoneagent.core.ports.UiAction
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/** The system settings app. */
private const val SETTINGS = "com.android.settings"
private const val WINDOW_STATE = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED

/**
 * A tap allowed on one page and made once the page around the element at the point changed, the
 * element saying all it said and pairing as before: the port's check, the production policy
 * judging the call again on the port's read with what it was allowed in (`rejudge`), keeps the
 * touch from being made when the policy would no longer allow it (REJUDGED, no stroke), and lets
 * it through when the page is the same. A clock that ticked in the window lets a touch through as
 * found with digits left out (DIGITS_ONLY) only where the policy lets that through: a plain
 * navigation; a word or a count in the name of what is tapped is not left out (MOVED). Each at
 * both details, on the real port and rules.
 */
@RunWith(AndroidJUnit4::class)
class RejudgeTouchTest {
    private val rules = PolicyRules(setOf(OWN), setOf("PhoneAgent"))
    private val task = TaskId("t1")

    /** The point (500, 300), made at the pixel (500, 601), on [small] and [box]. */
    private val point = Target.Point(500, 300)
    private val small = Rect(480, 550, 530, 650)
    private val box = Rect(200, 550, 800, 650)

    private val rejudged = ActionOutcome.Status.StaleRef(StaleReason.REJUDGED)

    /** Takes every class of a window-state change but a platform dialog for an activity, which a snapshot names. */
    private val activities: ScreenSystem =
        object : ScreenSystem by TestSystem() {
            override fun isActivity(
                packageName: String,
                className: String,
            ): Boolean = !className.startsWith("android.app.")
        }

    /** What a tap came to: its status, the strokes made, and the verdict it was made or refused on. */
    private data class Seen(
        val status: ActionOutcome.Status,
        val strokes: Int,
        val atExecution: String,
    )

    /** A page, as it is when the tap is allowed ([changed] false) and when it is made. */
    private class Shape(
        val level: SecurityLevel,
        val approve: Boolean,
        val page: FakeHost.(changed: Boolean) -> Unit,
    )

    private fun text(
        said: String,
        bounds: Rect = Rect(100, 100, 900, 170),
    ): AccessibilityNodeInfo = node("android.widget.TextView", bounds) { text = said }

    private fun clock(time: String): AccessibilityNodeInfo = text(time, Rect(100, 1200, 900, 1270))

    private fun edit(
        said: String,
        bounds: Rect,
        focused: Boolean = false,
    ): AccessibilityNodeInfo =
        node("android.widget.EditText", bounds) {
            text = said
            isEditable = true
            isFocused = focused
        }

    private fun tap(planned: ScreenSnapshot): ToolCall {
        val args =
            mapOf(
                "screen" to JsonPrimitive(planned.id.value),
                "x" to JsonPrimitive(point.x),
                "y" to JsonPrimitive(point.y),
            )
        return ToolCall(ToolCallId("c1"), task, SessionId("s1"), "phone_tap", JsonObject(args), "继续")
    }

    private fun context(
        level: SecurityLevel,
        screen: ScreenSnapshot,
        approved: ConfirmCard? = null,
    ) = PolicyContext(
        task,
        level,
        unattended = false,
        screen = screen,
        operatedPackages = setOf(APP),
        approved = approved,
    )

    private fun judged(
        call: ToolCall,
        ctx: PolicyContext,
    ): Verdict = rules.engine.evaluate(call, rules.resolver.resolve(call, RiskClass.WRITE, ctx.screen), ctx)

    /** The production check for [call] allowed in [allowedIn], noting each match and verdict in [verdicts]. */
    private fun checkOf(
        call: ToolCall,
        allowedIn: PolicyContext,
        verdicts: MutableList<Pair<TouchMatch, Verdict>>,
    ): ActionCheck =
        object : ActionCheck {
            override suspend fun proceed(read: ScreenSnapshot): Boolean = proceed(read, TouchMatch.EXACT)

            override suspend fun proceed(
                read: ScreenSnapshot,
                match: TouchMatch,
            ): Boolean {
                val verdict =
                    rejudge(
                        call,
                        RiskClass.WRITE,
                        read,
                        match,
                        allowedIn,
                        rules.resolver,
                        rules.engine,
                    ).verdict
                verdicts += match to verdict
                return verdict == Verdict.Allow
            }
        }

    /** A verdict at execution as shown, the match before it unless exact. */
    private fun Pair<TouchMatch, Verdict>.shown(): String =
        listOfNotNull(first.takeIf { it != TouchMatch.EXACT }?.name, second.shown()).joinToString(" ")

    private fun Verdict.shown(): String =
        when (this) {
            Verdict.Allow -> {
                "Allow"
            }

            is Verdict.Confirm -> {
                listOfNotNull(
                    "Confirm",
                    card.reason.name,
                    card.content,
                    card.amount?.minor,
                ).joinToString(" ")
            }

            is Verdict.HandOff -> {
                "HandOff $kind"
            }

            is Verdict.Refuse -> {
                "Refuse $reason"
            }
        }

    /**
     * Shows [shape]'s first page, reads it, judges the tap on it (approving its card and judging
     * it again on a fresh read where the shape approves), shows the page [changed] or not, and taps.
     */
    private suspend fun TestScope.seen(
        shape: Shape,
        detail: SnapshotDetail,
        changed: Boolean,
    ): Seen {
        val host = FakeHost()
        val port = mainPort(host, activities)
        host.(shape.page)(false)
        val planned = port.snapshot(SnapshotOptions(detail = detail))
        val call = tap(planned)
        val first = judged(call, context(shape.level, planned))
        val allowedIn =
            if (shape.approve) {
                val card = (first as Verdict.Confirm).card
                val askedOn = JudgedRead(planned, rules.resolver.resolve(call, RiskClass.WRITE, planned))
                context(shape.level, port.snapshot(SnapshotOptions(detail = detail)), card).copy(approvedOn = askedOn)
            } else {
                context(shape.level, planned)
            }
        assertEquals("allowed first", Verdict.Allow, judged(call, allowedIn))
        host.(shape.page)(changed)
        val verdicts = mutableListOf<Pair<TouchMatch, Verdict>>()
        val outcome =
            port.act(
                UiAction.Tap(point),
                planned.id,
                allowedIn.screen!!.id,
                checkOf(call, allowedIn, verdicts),
            )
        return Seen(outcome.status, host.gestures.size, verdicts.joinToString { it.shown() }.ifEmpty { "unasked" })
    }

    /** [shape] made on its changed page and, as the control, on its first page, at each detail. */
    private suspend fun TestScope.both(shape: Shape): List<Seen> =
        SnapshotDetail.entries.flatMap { detail ->
            listOf(seen(shape, detail, changed = true), seen(shape, detail, changed = false))
        }

    private val shapes: Map<String, Shape> =
        mapOf(
            "the field in 清空's row moved away" to
                Shape(SecurityLevel.STANDARD, approve = false) { changed ->
                    val field = edit("Draft", if (changed) Rect(100, 750, 470, 850) else Rect(100, 550, 470, 650))
                    show(clock("00:01"), field, button("清空", small, viewId = "clear"))
                },
            "the focus moved to another draft after the send was approved" to
                Shape(SecurityLevel.STANDARD, approve = true) { changed ->
                    show(
                        clock("00:01"),
                        edit("draft one", Rect(100, 900, 400, 1000), focused = !changed),
                        edit("draft two", Rect(600, 900, 900, 1000), focused = changed),
                        button("发送", small, viewId = "send"),
                    )
                },
            "the draft changed after the send was approved" to
                Shape(SecurityLevel.STANDARD, approve = true) { changed ->
                    show(
                        clock("00:01"),
                        edit(if (changed) "draft two" else "draft one", Rect(100, 900, 400, 1000), focused = true),
                        edit("another draft", Rect(600, 900, 900, 1000)),
                        button("发送", small, viewId = "send"),
                    )
                },
            "the amount in the draft changed after the send was approved" to
                Shape(SecurityLevel.STANDARD, approve = true) { changed ->
                    show(
                        clock("00:01"),
                        edit(if (changed) "转账 1000 元" else "转账 100 元", Rect(100, 900, 900, 1000), focused = true),
                        button("发送", small, viewId = "send"),
                    )
                },
            "another row of the list now says it is a checkout" to
                Shape(SecurityLevel.STANDARD, approve = false) { changed ->
                    val list =
                        node("androidx.recyclerview.widget.RecyclerView", Rect(0, 0, 1000, 2000)) {
                            isScrollable = true
                            collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
                        }.with(
                            node(
                                "android.widget.FrameLayout",
                                Rect(0, 100, 1000, 200),
                            ).with(text(if (changed) "确认订单" else "商品详情")),
                            node("android.widget.FrameLayout", Rect(0, 300, 1000, 400))
                                .with(text(if (changed) "合计 ¥128.00" else "库存 12 件", Rect(100, 300, 900, 370))),
                            node(
                                "android.widget.FrameLayout",
                                Rect(0, 500, 1000, 700),
                            ).with(button("继续", box, viewId = "go")),
                        )
                    show(list)
                },
            "the draft changed before a send the level lets through" to
                Shape(SecurityLevel.AUTONOMOUS, approve = false) { changed ->
                    show(
                        clock("00:01"),
                        edit(if (changed) "转账 1000 元" else "转账 100 元", Rect(100, 900, 900, 1000), focused = true),
                        button("发送", small, viewId = "send"),
                    )
                },
            "the clock ticked before a tap that opens a page" to
                Shape(SecurityLevel.STANDARD, approve = false) { changed ->
                    show(clock(if (changed) "10:00" else "09:59"), button("查看详情", small, viewId = "open"))
                },
            "the clock ticked before a deletion the level lets through" to
                Shape(SecurityLevel.AUTONOMOUS, approve = false) { changed ->
                    show(clock(if (changed) "10:00" else "09:59"), button("删除", small, viewId = "delete"))
                },
            "the clock ticked after the send was approved" to
                Shape(SecurityLevel.STANDARD, approve = true) { changed ->
                    show(
                        clock(if (changed) "10:00" else "09:59"),
                        edit("draft one", Rect(100, 900, 900, 1000), focused = true),
                        button("发送", small, viewId = "send"),
                    )
                },
            "the total gained a digit after the pay was approved" to
                Shape(SecurityLevel.STANDARD, approve = true) { changed ->
                    show(
                        text("确认订单"),
                        text(if (changed) "合计 ¥1280.00" else "合计 ¥128.00", Rect(100, 1300, 900, 1370)),
                        button("确认付款", box, viewId = "pay"),
                    )
                },
            "the record number changed before a deletion the level lets through" to
                Shape(SecurityLevel.AUTONOMOUS, approve = false) { changed ->
                    show(text(if (changed) "订单 1002" else "订单 1001"), button("删除", box, viewId = "delete"))
                },
            "the recipient at the top changed after the send was approved" to
                Shape(SecurityLevel.STANDARD, approve = true) { changed ->
                    // A header in a list: the window around the button reads alike.
                    val header =
                        node("androidx.recyclerview.widget.RecyclerView", Rect(0, 0, 1000, 200)) {
                            isScrollable = true
                            collectionInfo = AccessibilityNodeInfo.CollectionInfo(-1, 1, false)
                        }.with(
                            node("android.widget.FrameLayout", Rect(0, 50, 1000, 150))
                                .with(text(if (changed) "李四" else "张三", Rect(100, 60, 900, 130))),
                        )
                    show(
                        header,
                        edit("draft one", Rect(100, 900, 900, 1000), focused = true),
                        button("发送", small, viewId = "send"),
                    )
                },
            "the settings page turned into a sensitive one before a tap the level lets through" to
                Shape(SecurityLevel.AUTONOMOUS, approve = false) { changed ->
                    val activity = if (changed) "AccessibilitySettings" else "SubSettings"
                    show(button("查看详情", small, SETTINGS, viewId = "open"), pkg = SETTINGS)
                    windowStates =
                        listOf(
                            A11yEvent(0, WINDOW_STATE, SETTINGS, "$SETTINGS.$activity", 1),
                        )
                },
            "a settings dialog came to sit over a sensitive page before a tap the level lets through" to
                Shape(SecurityLevel.AUTONOMOUS, approve = false) { changed ->
                    // A modal dialog: the page under it is not reported, only the change that opened it.
                    val page = if (changed) "AccessibilitySettings" else "SubSettings"
                    show(button("确定", small, SETTINGS, viewId = "ok"), pkg = SETTINGS)
                    windowStates =
                        listOf(
                            A11yEvent(0, WINDOW_STATE, SETTINGS, "android.app.AlertDialog", 1),
                            A11yEvent(0, WINDOW_STATE, SETTINGS, "$SETTINGS.$page", 9),
                        )
                },
            "a count changed in the name of what is tapped" to
                Shape(SecurityLevel.STANDARD, approve = false) { changed ->
                    show(clock("09:59"), button(if (changed) "查看 4 条回复" else "查看 3 条回复", small, viewId = "open"))
                },
            "a word changed beside the clock before a tap that opens a page" to
                Shape(SecurityLevel.STANDARD, approve = false) { changed ->
                    show(
                        clock("09:59"),
                        text(if (changed) "确认订单" else "商品详情"),
                        button("查看详情", small, viewId = "open"),
                    )
                },
        )

    @Test
    fun aTapIsNotMadeWhereThePolicyNoLongerAllowsItAndIsMadeWhereThePageIsTheSame() =
        runTest(timeout = 120.seconds) {
            val made = { verdict: String -> Seen(ActionOutcome.Status.Ok, 1, verdict) }
            val refused = { verdict: String -> Seen(rejudged, 0, verdict) }
            val moved = Seen(ActionOutcome.Status.StaleRef(StaleReason.MOVED), 0, "unasked")
            val expected =
                mapOf(
                    "the field in 清空's row moved away" to listOf(refused("Confirm DELETE"), made("Allow")),
                    "the focus moved to another draft after the send was approved" to
                        listOf(refused("Confirm OUTWARD draft two"), made("Allow")),
                    "the draft changed after the send was approved" to
                        listOf(refused("Confirm OUTWARD draft two"), made("Allow")),
                    "the amount in the draft changed after the send was approved" to
                        listOf(refused("Confirm OUTWARD 转账 1000 元"), made("Allow")),
                    "another row of the list now says it is a checkout" to
                        listOf(refused("Confirm SPEND 12800"), made("Allow")),
                    "the draft changed before a send the level lets through" to
                        listOf(refused("Refuse call.changed_at_execution"), made("Allow")),
                    "the clock ticked before a tap that opens a page" to
                        listOf(made("DIGITS_ONLY Allow"), made("Allow")),
                    "the clock ticked before a deletion the level lets through" to
                        listOf(refused("DIGITS_ONLY Refuse call.changed_digits"), made("Allow")),
                    "the clock ticked after the send was approved" to
                        listOf(refused("DIGITS_ONLY Refuse call.changed_digits"), made("Allow")),
                    "the total gained a digit after the pay was approved" to
                        listOf(refused("DIGITS_ONLY Refuse call.changed_digits"), made("Allow")),
                    "the record number changed before a deletion the level lets through" to
                        listOf(refused("DIGITS_ONLY Refuse call.changed_digits"), made("Allow")),
                    "the recipient at the top changed after the send was approved" to
                        listOf(refused("Confirm OUTWARD draft one"), made("Allow")),
                    "the settings page turned into a sensitive one before a tap the level lets through" to
                        listOf(refused("Refuse hard.sensitive_settings"), made("Allow")),
                    "a settings dialog came to sit over a sensitive page before a tap the level lets through" to
                        listOf(refused("Refuse hard.sensitive_settings"), made("Allow")),
                    "a count changed in the name of what is tapped" to listOf(moved, made("Allow")),
                    "a word changed beside the clock before a tap that opens a page" to listOf(moved, made("Allow")),
                ).mapValues { (_, cells) -> cells + cells }

            val seen = shapes.mapValues { (_, shape) -> both(shape) }

            assertEquals(expected, seen)
        }
}
