package dev.phoneagent.app.platform

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.policy.JudgedRead
import dev.phoneagent.core.policy.PolicyContext
import dev.phoneagent.core.policy.SecurityLevel
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.PolicyRules
import dev.phoneagent.core.ports.Bounds
import dev.phoneagent.core.ports.ElementRef
import dev.phoneagent.core.ports.ElementRole
import dev.phoneagent.core.ports.ElementState
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.TreeQuality
import dev.phoneagent.core.ports.UiElement
import dev.phoneagent.core.screen.SensitiveNumbers
import dev.phoneagent.core.tool.RiskClass
import dev.phoneagent.core.tool.ToolCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One check: what [actual] must give on every platform. */
class PlatformCell(
    val name: String,
    val expected: String,
    val actual: () -> String,
)

/**
 * Text the policy and the screen masking read through regexes, with what each must give: the same
 * table runs on the JVM (`PlatformTextJvmTest`) and on a device (`PlatformTextDeviceTest`), where
 * java.util.regex is ICU. Only public API is used, as the app uses it. The JVM tests of core
 * (`PlatformTextTest`, `SensitiveNumbersTest`) pin the same results; a change of rules updates both.
 */
object PlatformTextTable {
    private val rules = PolicyRules(setOf("dev.phoneagent"), setOf("PhoneAgent"))

    /** The cells whose [PlatformCell.actual] differs from [PlatformCell.expected], each as a line. */
    fun mismatches(): List<String> =
        cells().mapNotNull { cell ->
            val actual = cell.actual()
            if (actual == cell.expected) null else "${cell.name}: expected <${cell.expected}> but was <$actual>"
        }

    /** Every cell, in a fixed order. */
    fun cells(): List<PlatformCell> = spaces() + leading() + digits() + lengths() + amounts() + masks()

    /** Whitespace outside ASCII reads as a space: the label decides as it does with ' '. */
    private fun spaces(): List<PlatformCell> =
        listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
            SPACED.flatMap { (label, expected) ->
                (listOf("SPACE" to " ") + SPACES).map { (name, space) ->
                    val said = label.replace(" ", space)
                    PlatformCell("$path '$label' with $name", expected) { decide(path, said) }
                }
            }
        }

    /** A label that starts with NEL, or has one inside a word, reads as the label without it. */
    private fun leading(): List<PlatformCell> =
        listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
            NEL_LABELS.map { (label, expected) ->
                val said = label.replace("<NEL>", point(NEL))
                PlatformCell("$path '$label'", expected) { decide(path, said) }
            }
        }

    /** Digits outside ASCII do not count towards labelMax: a short label with a strong word asks on every path. */
    private fun lengths(): List<PlatformCell> =
        Path.entries.flatMap { path ->
            LONG_DIGITS.map { (said, expected) ->
                PlatformCell("$path '$said'", expected.getValue(path)) { decide(path, said) }
            }
        }

    /**
     * Digits outside ASCII: a size in them is no size, so a delete still asks; amounts and counts in
     * them hide no word and lengthen no label, so each label decides as it does in ASCII digits, on
     * every path (English ones where no send was confirmed yet).
     */
    private fun digits(): List<PlatformCell> =
        listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
            DIGITS.map { (said, expected) -> PlatformCell("$path '$said'", expected) { decide(path, said) } }
        } +
            Path.entries.flatMap { path ->
                NUMBERED.map { (said, fresh, expected) ->
                    PlatformCell("$path '$said'", expected.getValue(path)) { decide(path, said, fresh) }
                }
            } +
            DIGIT_BEFORE.map { (said, expected) ->
                PlatformCell("CONTROL '$said'", expected) { decide(Path.CONTROL, said) }
            }

    /** A price in digits outside ASCII is unclear: no amount on the card, and an approval does not carry over. */
    private fun amounts(): List<PlatformCell> =
        listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
            AMOUNTS.map { (said, expected) ->
                PlatformCell("$path '$said' approved", expected) { approved(path, said) }
            }
        }

    private fun masks(): List<PlatformCell> =
        MASKS.map { (text, expected) -> PlatformCell("mask '$text'", expected) { SensitiveNumbers.mask(text) } }

    /** The risk the tapped element is marked with, and the verdict for the tap; [fresh]: no send confirmed yet. */
    private fun decide(
        path: Path,
        said: String,
        fresh: Boolean = false,
    ): String {
        val (s, tapped) = ChatScreens.on(path, said)
        val call = ChatScreens.tap(tapped.ref.value)
        val kind = rules.lexicon.activationRisk(tapped, s)?.kind
        val context = ChatScreens.sent(s).let { if (fresh) it.copy(outwardConfirmedPackages = emptySet()) else it }
        val verdict = rules.engine.evaluate(call, rules.resolver.resolve(call, RiskClass.WRITE, s), context)
        return "${kind ?: "-"} ${shown(verdict)}"
    }

    /** The verdict for the tap, then the verdict once the card it asked with is approved. */
    private fun approved(
        path: Path,
        said: String,
    ): String {
        val (s, tapped) = ChatScreens.on(path, said)
        val call = ChatScreens.tap(tapped.ref.value)
        val intent = rules.resolver.resolve(call, RiskClass.WRITE, s)
        val context = ChatScreens.sent(s)
        val asked = rules.engine.evaluate(call, intent, context)
        val again =
            (asked as? Verdict.Confirm)?.let {
                rules.engine.evaluate(
                    call,
                    intent,
                    context.copy(approved = it.card, approvedOn = JudgedRead(s, intent)),
                )
            }
        return "${shown(asked)}, then ${again?.let(::shown)}"
    }

    private fun shown(verdict: Verdict): String =
        when (verdict) {
            is Verdict.Confirm -> {
                "confirm ${verdict.card.reason} content=${verdict.card.content} amount=${verdict.card.amount}"
            }

            Verdict.Allow -> {
                "allow"
            }

            is Verdict.HandOff -> {
                "hand_off ${verdict.kind}"
            }

            is Verdict.Refuse -> {
                "refuse ${verdict.reason}"
            }
        }
}

/** Where a label is: a control's own label, a dialog's text, one text of a row. */
private enum class Path { CONTROL, DIALOG, ROW }

/** A chat with 张三 (draft 明天见), built from public types as the screen port builds it. */
private object ChatScreens {
    private const val APP = "com.example.chat"
    private val DRAFT_STATES = setOf(ElementState.EDITABLE, ElementState.CLICKABLE, ElementState.FOCUSED)

    /** The chat saying [said] on [path], and the element tapped on it. */
    fun on(
        path: Path,
        said: String,
    ): Pair<ScreenSnapshot, UiElement> {
        val tapped =
            when (path) {
                Path.CONTROL -> el("e1", said, Bounds(820, 900, 999, 960))
                Path.DIALOG -> el("b1", "OK", Bounds(0, 400, 100, 450)).copy(window = 1)
                Path.ROW -> el("e1", null, Bounds(0, 300, 999, 400))
            }
        val texts =
            when (path) {
                Path.CONTROL -> {
                    emptyList()
                }

                Path.DIALOG -> {
                    listOf(text("t3", "$said?", Bounds(0, 300, 500, 340)).copy(window = 1))
                }

                Path.ROW -> {
                    listOf(
                        text("t4", "Alice", Bounds(0, 300, 500, 340)).copy(parent = ElementRef("e1")),
                        text("t5", said, Bounds(0, 350, 500, 390)).copy(parent = ElementRef("e1")),
                    )
                }
            }
        val draft =
            el("e2", null, Bounds(0, 900, 800, 960))
                .copy(role = ElementRole.INPUT, hint = "发消息", value = "明天见", states = DRAFT_STATES)
        val snapshot =
            ScreenSnapshot(
                id = SnapshotId("s1"),
                surface = SurfaceRef(2, SurfaceKind.AGENT),
                pkg = APP,
                activity = null,
                elements = listOf(text("t1", "张三", Bounds(0, 40, 500, 100)), draft, tapped) + texts,
                ocr = null,
                quality = TreeQuality.GOOD,
                flags = emptySet(),
                fingerprint = "fp-s1",
            )
        return snapshot to tapped
    }

    fun tap(ref: String): ToolCall =
        ToolCall(
            id = ToolCallId("c1"),
            taskId = TaskId("t1"),
            sessionId = SessionId("s1"),
            name = "phone_tap",
            args = JsonObject(mapOf("screen" to JsonPrimitive("s1"), "ref" to JsonPrimitive(ref))),
            reason = "给张三发消息",
        )

    /** At 标准, in an app that has had a send confirmed: a part that deletes asks, one that only sends does not. */
    fun sent(s: ScreenSnapshot): PolicyContext =
        PolicyContext(
            taskId = TaskId("t1"),
            level = SecurityLevel.STANDARD,
            unattended = false,
            screen = s,
            operatedPackages = setOf(APP),
            outwardConfirmedPackages = setOf(APP),
        )

    private fun el(
        ref: String,
        name: String?,
        bounds: Bounds,
    ): UiElement =
        UiElement(
            ref = ElementRef(ref),
            role = ElementRole.BUTTON,
            name = name,
            value = null,
            hint = null,
            bounds = bounds,
            states = setOf(ElementState.CLICKABLE),
            secret = false,
            parent = null,
            window = null,
            resourceId = null,
        )

    private fun text(
        ref: String,
        name: String,
        bounds: Bounds,
    ): UiElement = el(ref, name, bounds).copy(role = ElementRole.TEXT, states = emptySet())
}

/** [code] as a string, so the table has no escapes. */
private fun point(code: Int): String = String(Character.toChars(code))

/** ARABIC-INDIC DIGIT ZERO; the other nine follow it. */
private const val ARABIC_ZERO = 0x0660

/** [ascii] with its digits written in Arabic-Indic digits (U+0660–U+0669). */
private fun arabic(ascii: String): String =
    ascii.map { if (it in '0'..'9') point(ARABIC_ZERO + (it - '0')) else it.toString() }.joinToString("")

/** The White_Space characters outside ASCII that NFKC keeps, and two it makes a space. */
private val SPACES: List<Pair<String, String>> =
    listOf("NEL" to 0x85, "OGHAM" to 0x1680, "LS" to 0x2028, "PS" to 0x2029, "NBSP" to 0xA0, "IDEOGRAPHIC" to 0x3000)
        .map { (name, code) -> name to point(code) }

/** NEXT LINE, which NFKC keeps and [Char.isWhitespace] does not know. */
private const val NEL = 0x85

/** The ones of [SPACES] that break a line. */
private val LINE_BREAKS = setOf("NEL", "LS", "PS")

private const val DELETE_ASKS = "DELETE confirm DELETE content=null amount=null"
private const val SENDS_AND_DELETES = "DELETE confirm DELETE content=明天见 amount=null"
private const val PAY_ASKS = "SPEND confirm SPEND content=null amount=null"
private const val PASSES = "- allow"
private const val ASKS_AGAIN = "confirm SPEND content=null amount=null, then confirm SPEND content=null amount=null"

/** Labels with spaces, and what a tap on them gives on a control and in a dialog, with any of [SPACES]. */
private val SPACED: List<Pair<String, String>> =
    listOf(
        "Yes, delete" to DELETE_ASKS,
        "Send & delete" to SENDS_AND_DELETES,
        "Send / delete" to SENDS_AND_DELETES,
        "Send code" to PASSES,
        "Send the code" to PASSES,
        "Resend code" to PASSES,
        "Pay now" to PAY_ASKS,
        "支付 20 元" to "SPEND confirm SPEND content=null amount=Money(minor=2000, currency=CNY)",
    )

/** Labels with NEL before or inside the word, and what a tap gives on a control and in a dialog. */
private val NEL_LABELS: List<Pair<String, String>> =
    listOf(
        "<NEL>Pay now" to PAY_ASKS,
        "<NEL>Delete" to DELETE_ASKS,
        "<NEL>Send" to "OUTWARD allow",
        "<NEL>Transfer" to PAY_ASKS,
        "删<NEL>除" to DELETE_ASKS,
    )

/** Fifty Arabic-Indic digits: more than labelMax and contextMax characters, none of which counts. */
private val FIFTY = arabic("1234567890".repeat(DIGIT_RUNS))
private const val DIGIT_RUNS = 5

/** A strong word with [FIFTY] before, after or next to it, and what a tap gives on each path. */
private val LONG_DIGITS: List<Pair<String, Map<Path, String>>> =
    listOf("删除" to DELETE_ASKS, "支付" to PAY_ASKS).flatMap { (word, asks) ->
        listOf("$word $FIFTY", "$FIFTY $word", "$word$FIFTY", "$FIFTY$word").map { said ->
            said to Path.entries.associateWith { asks }
        }
    }

/** Sizes and numbers: the ASCII reading leaves those in other digits in the label, so the delete asks. */
private val DIGITS: List<Pair<String, String>> =
    listOf(
        "清空缓存 ${arabic("128")}MB" to DELETE_ASKS,
        "删除缓存 ${arabic("128")}MB" to DELETE_ASKS,
        "清空缓存 ${arabic("128")}" to DELETE_ASKS,
        "清空缓存 128MB" to PASSES,
        "删除缓存 128MB" to PASSES,
        "清空缓存 128" to PASSES,
    )

private const val PAYS_FOR_DRAFT = "SPEND confirm SPEND content=明天见 amount=null"
private const val SENDS = "OUTWARD confirm OUTWARD content=明天见 amount=null"

/** A label in Arabic-Indic digits, whether it is read before any send was confirmed, and what a tap gives where. */
private data class Numbered(
    val said: String,
    val fresh: Boolean,
    val expected: Map<Path, String>,
)

/**
 * An exact word with an amount around it, units that would lengthen a text past its limit, an
 * exact English phrase with a count: each decides as its ASCII form does (policy-rules.md §3.2).
 */
private val NUMBERED: List<Numbered> =
    listOf(
        "订阅 ¥20" to PAY_ASKS,
        "开通会员 ¥15/月" to PAY_ASKS,
        "开通 20 元" to PAY_ASKS,
        "预订 ¥200" to PAY_ASKS,
        "发红包 ¥5" to PAYS_FOR_DRAFT,
        "红包 8.88 元" to PAYS_FOR_DRAFT,
        "立即开通 ¥15起" to PAY_ASKS,
        "订阅 US$5/月" to PAY_ASKS,
        "确认预订 ¥1,299.00" to PAY_ASKS,
        "开通会员 15元/月" to PAY_ASKS,
        "删除" + "3张".repeat(39) to DELETE_ASKS,
        "全部" + "3张".repeat(11) + "删除" to DELETE_ASKS,
        "照片3张视频3个文件3份记录3项全部删除" to DELETE_ASKS,
        "本次将向对方转账" + " ¥3,000.00".repeat(6) to PAYS_FOR_DRAFT,
    ).map { (said, asks) -> Numbered(arabic(said), false, Path.entries.associateWith { asks }) } +
        Numbered(
            arabic("将删除" + "、照片3张".repeat(12)),
            false,
            mapOf(Path.CONTROL to DELETE_ASKS, Path.DIALOG to DELETE_ASKS, Path.ROW to PASSES),
        ) +
        listOf("Comment 23", "Submit 1", "Invite 3", "Call 10086").map { said ->
            Numbered(arabic(said), true, Path.entries.associateWith { SENDS })
        } +
        // Each reading finds a risk, one milder than the other's: the more severe is kept.
        listOf(arabic("Send 删除" + "3张".repeat(39)), "发送 删除${arabic("3")}中").map { said ->
            Numbered(said, false, Path.entries.associateWith { SENDS_AND_DELETES })
        }

/**
 * A digit right before a number keeps it from starting there, also one outside the basic plane (Brahmi,
 * Osmanya and Adlam zero) or two of them; a letter outside the basic plane (Osmanya alef) does not.
 */
private val BEFORE_FIVE: List<String> =
    listOf(point(0x11066), point(0x104A0), point(0x1E950), arabic("3"), arabic("33"), point(0x10480))

/** Pay buttons: a price in digits outside ASCII is unclear, so the card has no amount and asks again once approved. */
private val AMOUNTS: List<Pair<String, String>> =
    listOf(
        "立即支付 ¥${arabic("39")}" to ASKS_AGAIN,
        "立即支付 ¥39" to "confirm SPEND content=null amount=Money(minor=3900, currency=null), then allow",
        "支付 ${arabic("20")}元" to ASKS_AGAIN,
        "支付 20元" to "confirm SPEND content=null amount=Money(minor=2000, currency=CNY), then allow",
    ) +
        BEFORE_FIVE.zip(
            List(BEFORE_FIVE.size - 1) { NO_AMOUNT } +
                "confirm SPEND content=null amount=Money(minor=500, currency=CNY), then allow",
        ) { before, expected ->
            "立即支付 .${before}5元" to expected
        }

/**
 * The labels of core's PlatformTextTest: a prefix, each of [BEFORE_FIVE], then "5元"; and what a tap on
 * a control gives for each. A label's trailing characters outside the basic plane are trimmed as
 * punctuation is (`Text.bare` reads UTF-16 units, on every platform), so "订阅 ," before one of them
 * is the exact word.
 */
private val DIGIT_BEFORE: List<Pair<String, String>> =
    listOf(
        "删除." to listOf(DELETE_ASKS, DELETE_ASKS, DELETE_ASKS, DELETE_ASKS, DELETE_ASKS, DELETE_ASKS),
        "订阅 ," to listOf(PAY_ASKS, PAY_ASKS, PAY_ASKS, PASSES, PASSES, PAYS_FIVE),
        "¥." to listOf(PASSES, PASSES, PASSES, PASSES, PASSES, PASSES),
        "订阅 " to listOf(PAY_ASKS, PAY_ASKS, PAY_ASKS, PAY_ASKS, PAY_ASKS, PAYS_FIVE),
    ).flatMap { (prefix, expected) -> BEFORE_FIVE.zip(expected) { before, gives -> "$prefix${before}5元" to gives } }

private const val PAYS_FIVE = "SPEND confirm SPEND content=null amount=Money(minor=500, currency=CNY)"
private const val NO_AMOUNT = "confirm SPEND content=null amount=null, then allow"

/** Letters the label fold reads: long s, the Kelvin sign, sharp s, dotted and dotless i, ligatures, and lookalikes. */
private const val LONG_S = 0x17F
private const val KELVIN = 0x212A
private const val SHARP_S = 0xDF
private const val DOTTED_I = 0x130
private const val DOTLESS_I = 0x131
private const val ACUTE = 0x301
private const val E_ACUTE = 0xE9
private const val FF = 0xFB00
private const val FI = 0xFB01
private const val ST = 0xFB06
private const val FULL_WIDTH_A = 0xFF41

/** Combining marks outside the basic plane (BRAHMI SIGN CANDRABINDU, a musical stem, VARIATION SELECTOR-17). */
private val SUPPLEMENTARY_MARKS = listOf(0x11000, 0x1D165, 0xE0100)

/** "order" in full-width letters: no ASCII label. */
private val FULL_WIDTH_ORDER = "order".map { point(FULL_WIDTH_A + (it - 'a')) }.joinToString("")

/** The Latin ligatures ﬀ to ﬆ, whose folds are longer than they are. */
private val LIGATURES = (FF..ST).joinToString("") { point(it) }

/** A test card number (Luhn-valid, not issued), and its label. */
private const val CARD = "6222021234567894"
private const val CARD_LABEL = "「疑似银行卡 尾号7894」"
private const val CARD_GROUP = 4

/**
 * Texts and what the screen masking makes of them; a line break between the groups makes the label
 * neutral, and a combining mark before an order label makes it no label, also one outside the basic plane.
 */
private val MASKS: List<Pair<String, String>> =
    listOf(
        "卡号 $CARD" to "卡号 $CARD_LABEL",
        "CARD $CARD" to "CARD $CARD_LABEL",
        "Order No. $CARD" to "Order No. $CARD",
        "ORDER NO. $CARD" to "ORDER NO. $CARD",
        "tracking number: $CARD" to "tracking number: $CARD",
        "${point(LONG_S)}erial no. $CARD" to "${point(LONG_S)}erial no. $CARD",
        "trac${point(KELVIN)}ing number $CARD" to "trac${point(KELVIN)}ing number $CARD",
        "${point(DOTTED_I)}order No. $CARD" to "${point(DOTTED_I)}order No. $CARD_LABEL",
        "e${point(ACUTE)}order No. $CARD" to "e${point(ACUTE)}order No. $CARD_LABEL",
        "${point(E_ACUTE)}order No. $CARD" to "${point(E_ACUTE)}order No. $CARD",
        "$FULL_WIDTH_ORDER No. $CARD" to "$FULL_WIDTH_ORDER No. $CARD_LABEL",
        "ma${point(ST)}ercard Order No. $CARD" to "ma${point(ST)}ercard Order No. $CARD_LABEL",
        "vi${point(LONG_S)}a Order No. $CARD" to "vi${point(LONG_S)}a Order No. $CARD_LABEL",
        "ma${point(ST)}ercard $LIGATURES $CARD end" to "ma${point(ST)}ercard $LIGATURES $CARD_LABEL end",
        "$LIGATURES$LIGATURES Order No. $CARD" to "$LIGATURES$LIGATURES Order No. $CARD",
        "${point(FF)}card Order No. $CARD" to "${point(FF)}card Order No. $CARD_LABEL",
        "${point(SHARP_S)}visa Order No. $CARD" to "${point(SHARP_S)}visa Order No. $CARD_LABEL",
        "discard Order No. $CARD" to "discard Order No. $CARD",
        "${point(LONG_S)}card Order No. $CARD" to "${point(LONG_S)}card Order No. $CARD",
        "${point(FI)}ban Order No. $CARD" to "${point(FI)}ban Order No. $CARD",
        "${point(DOTTED_I)}card Order No. $CARD" to "${point(DOTTED_I)}card Order No. $CARD_LABEL",
        "v${point(DOTLESS_I)}sa Order No. $CARD" to "v${point(DOTLESS_I)}sa Order No. $CARD_LABEL",
        "V${point(DOTTED_I)}SA Order No. $CARD" to "V${point(DOTTED_I)}SA Order No. $CARD_LABEL",
        "${point(DOTLESS_I)}order No. $CARD" to "${point(DOTLESS_I)}order No. $CARD_LABEL",
        "${point(DOTTED_I)}nvoice No. $CARD" to "${point(DOTTED_I)}nvoice No. $CARD_LABEL",
    ) +
        SUPPLEMENTARY_MARKS.flatMap { mark ->
            listOf("Order No. ", "tracking number ").map { label ->
                "${point(mark)}$label$CARD" to "${point(mark)}$label$CARD_LABEL"
            }
        } +
        SPACES.map { (name, space) ->
            val label = if (name in LINE_BREAKS) "「已隐藏的号码」" else CARD_LABEL
            "卡号 ${CARD.chunked(CARD_GROUP).joinToString(space)}" to "卡号 $label"
        }
