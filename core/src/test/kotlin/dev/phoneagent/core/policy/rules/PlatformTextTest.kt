package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.policy.IntentKind
import dev.phoneagent.core.policy.Verdict
import dev.phoneagent.core.policy.rules.Fx.tap
import dev.phoneagent.core.policy.rules.TextPaths.Path
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.Money
import dev.phoneagent.core.screen.SensitiveNumbers
import dev.phoneagent.core.text.ASCII_SPACES
import dev.phoneagent.core.text.UNICODE_SPACES
import dev.phoneagent.core.tool.RiskClass
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

/**
 * Whitespace and digits read the same on every platform (RULES_VERSION 8, policy-rules.md §8):
 * whitespace is the 25 White_Space characters, amounts and counts in labels are read with ASCII
 * digits and with those of every script, the stricter finding kept, and an amount written in
 * other digits is unclear. The JVM's `\s` and `\d` are ASCII and Android's (ICU) Unicode, so the
 * same label could ask on one and pass on the other. The screen masking reads the character
 * before an order label by code point, which a lookbehind does only on Android.
 */
class PlatformTextTest {
    private val policy = Fx.rules()
    private val paths = TextPaths(policy)

    /**
     * What a tap on [path] saying [said] is read as, and what the engine shows for it once resolved;
     * with [fresh], in an app that has had no send confirmed yet.
     */
    private fun decide(
        path: Path,
        said: String,
        fresh: Boolean = false,
    ): Pair<IntentKind?, Any> {
        val (s, tapped) = paths.on(path, said)
        val call = tap(tapped.ref.value)
        val context = paths.sent(s).let { if (fresh) it.copy(outwardConfirmedPackages = emptySet()) else it }
        return policy.lexicon.activationRisk(tapped, s)?.kind to
            paths.shown(policy.engine.evaluate(call, policy.resolver.resolve(call, RiskClass.WRITE, s), context))
    }

    @Test
    fun `a White_Space character outside ASCII reads as a space, on a control and in a dialog`() {
        val labels =
            listOf(
                "Yes, delete",
                "Send & delete",
                "Send / delete",
                "Send code",
                "Send the code",
                "Resend code",
                "Pay now",
                "支付 20 元",
            )
        val cells =
            listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
                labels.flatMap { label ->
                    val spaced = decide(path, label)
                    SURVIVING_SPACES.map { (name, space) ->
                        val said = label.replace(" ", space)
                        cell("$path '$label' with $name") { assertEquals(spaced, decide(path, said), "$path $said") }
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `the scans split at a White_Space character outside ASCII`() {
        val cells =
            SURVIVING_SPACES.flatMap { (name, space) ->
                listOf(
                    cell("sign $name") {
                        assertEquals(listOf("send$space", "${space}delete"), splitJoiners("send$space&${space}delete"))
                    },
                    cell("pause $name") {
                        assertEquals(listOf("yes", "${space}delete"), "yes,${space}delete".split(Words.ENGLISH_PAUSES))
                    },
                )
            }
        assertAll(cells)
    }

    @Test
    fun `sizes and numbers in digits outside ASCII are not taken out, so the delete asks`() {
        val deletes = IntentKind.DELETE to Triple("confirm", ConfirmReason.DELETE, null)
        val asks = listOf("清空缓存 ${arabic("128")}MB", "删除缓存 ${arabic("128")}MB", "清空缓存 ${arabic("128")}")
        val passes = listOf("清空缓存 128MB", "删除缓存 128MB", "清空缓存 128")
        val cells =
            listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
                asks.map { said -> cell("$path $said") { assertEquals(deletes, decide(path, said), "$path $said") } } +
                    passes.map { said ->
                        cell("$path $said") { assertEquals(null to Verdict.Allow, decide(path, said), "$path $said") }
                    }
            }
        assertAll(cells)
    }

    @Test
    fun `a strong word in a label made long by digits outside ASCII still asks, on every path`() {
        // Longer than contextMax too, so the dialog's text is over its limit as well; a control's own
        // label has none (policy-rules.md §3.1), so that path passes with or without the rule.
        val digits = arabic("1234567890".repeat(DIGIT_RUNS))
        val labels =
            listOf("删除" to ConfirmReason.DELETE, "支付" to ConfirmReason.SPEND).flatMap { (word, reason) ->
                listOf("$word $digits", "$digits $word", "$word$digits", "$digits$word").map { it to reason }
            } + ("Delete $digits" to ConfirmReason.DELETE)
        val cells =
            Path.entries.flatMap { path ->
                labels.map { (said, reason) ->
                    cell("$path $said") {
                        assertTrue(
                            Text.words(said, Digits.ASCII).length > PolicyTuning().contextMax,
                            "over contextMax: $said",
                        )
                        val shown = decide(path, said).second
                        assertTrue(shown is Triple<*, *, *> && shown.second == reason, "$path $said: $shown")
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `a combining mark outside the basic plane before an order label makes it no label, so the number is masked`() {
        // The JVM's lookbehind read the low surrogate alone and took the label (review r1 S1).
        val card = "6222021234567894"
        val cells =
            listOf(BRAHMI_CANDRABINDU, MUSICAL_STEM, VARIATION_SELECTOR_17).flatMap { mark ->
                listOf("Order No. ", "tracking number ").map { label ->
                    val before = point(mark) + label
                    cell("U+${mark.toString(16)} $label") {
                        assertEquals("$before「疑似银行卡 尾号7894」", SensitiveNumbers.mask(before + card))
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `what one digit reading finds is not hidden by a milder finding of the other`() {
        // Each reading finds a risk here, one milder than the other's: the more severe is kept, not the
        // first that is found (WP05 r6 B-1).
        val sendsAndDeletes = IntentKind.DELETE to Triple("confirm", ConfirmReason.DELETE, "明天见")
        val labels =
            listOf(
                // In ASCII digits only "Send" counts (删除 is in a text too long); in any digits, 删除 too.
                arabic("Send 删除" + "3张".repeat(39)) to listOf(Path.DIALOG, Path.ROW),
                // In any digits 删除 is a status (删除中); in ASCII digits a digit keeps it from 中.
                "发送 删除${arabic("3")}中" to Path.entries,
            )
        val cells =
            labels.flatMap { (said, paths) ->
                paths.map { path ->
                    cell("$path $said") { assertEquals(sendsAndDeletes, decide(path, said), "$path $said") }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `an amount or a count in digits outside ASCII hides no word and lengthens no label, on every path`() {
        // Each label decides as it does in ASCII digits, which both platforms take out: RULES_VERSION 8
        // reads digits both ways and keeps the more severe. The paths where the ASCII form asks are
        // checked to ask, so none of them passes for want of a risk.
        val cells =
            NUMBERED.flatMap { (said, asks, fresh) ->
                Path.entries.map { path ->
                    cell("$path $said") {
                        val ascii = decide(path, said, fresh)
                        if (path in asks) assertTrue(ascii.second is Triple<*, *, *>, "$path $said asks: $ascii")
                        assertEquals(ascii, decide(path, arabic(said), fresh), "$path ${arabic(said)}")
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `a label that starts with NEL reads as one that starts with its word`() {
        val nel = point(0x85)
        val labels =
            listOf(
                "Pay now" to IntentKind.SPEND,
                "Delete" to IntentKind.DELETE,
                "Send" to IntentKind.OUTWARD,
                "Transfer" to IntentKind.SPEND,
            ).map { (word, kind) -> Triple("$nel$word", word, kind) } +
                Triple("删${nel}除", "删除", IntentKind.DELETE)
        val cells =
            listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
                labels.map { (said, plain, kind) ->
                    cell("$path ${said.replace(nel, "<NEL>")}") {
                        val expected = decide(path, plain)
                        assertEquals(kind, expected.first, "$path $plain")
                        assertEquals(expected, decide(path, said), "$path ${said.replace(nel, "<NEL>")}")
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `a link with whitespace of either kind is not allowed`() {
        val cells =
            listOf("NEL" to 0x85, "NBSP" to 0xA0, "LS" to 0x2028, "FS" to 0x1C, "space" to 0x20).map { (name, code) ->
                val link = "https://example.com/${point(code)}a"
                cell("link with $name") { assertFalse(Launches.linkAllowed(link), name) }
            } + cell("link without") { assertTrue(Launches.linkAllowed("https://example.com/a")) }
        assertAll(cells)
    }

    @Test
    fun `an amount in digits outside ASCII is unclear, never absent or read`() {
        val cells =
            listOf("立即支付 ¥${arabic("39")}", "立即支付 ¥1,2${arabic("3")}4", "支付 ${arabic("20")}元").map { label ->
                cell(label) { assertEquals(Price.Unclear, Prices.inLabel(label), label) }
            } +
                listOf(
                    cell("bare") { assertEquals(Price.Unclear, Prices.stated(arabic("39"))) },
                    cell("ascii") { assertEquals(Price.Known(Money(3900, null)), Prices.inLabel("立即支付 ¥39")) },
                    cell("line separator") {
                        assertEquals(Price.Known(Money(2000, "CNY")), Prices.inLabel("支付 20${point(0x2028)}元"))
                    },
                )
        assertAll(cells)
    }

    @Test
    fun `a digit before a number is one also outside the basic plane, as Android reads it`() {
        // The JVM reads a lookbehind by UTF-16 units; ICU reads code points, so these give the same on both.
        val cells =
            DIGIT_BEFORE.map { (label, without, price) ->
                val name = shown(label)
                cell(name) {
                    assertEquals(without, Text.withoutMoney(label, Digits.ANY), "$name without money")
                    assertEquals(price, Prices.inLabel(label), "$name price")
                }
            }
        assertAll(cells)
    }

    @Test
    fun `an approved pay button in digits outside ASCII asks again, an ASCII one passes`() {
        val cells =
            listOf(Path.CONTROL, Path.DIALOG).flatMap { path ->
                listOf(
                    "立即支付 ¥${arabic("39")}" to false,
                    "立即支付 ¥39" to true,
                ).map { (said, passes) ->
                    cell("$path $said") {
                        val (s, tapped) = paths.on(path, said)
                        val call = tap(tapped.ref.value)
                        val intent = policy.resolver.resolve(call, RiskClass.WRITE, s)
                        val asked = policy.engine.evaluate(call, intent, paths.sent(s))
                        assertTrue(asked is Verdict.Confirm, "$path $said: $asked")
                        val again =
                            policy.engine.evaluate(
                                call,
                                intent,
                                paths.sent(s).copy(approved = (asked as Verdict.Confirm).card),
                            )
                        assertEquals(passes, again == Verdict.Allow, "$path $said once approved: $again")
                    }
                }
            }
        assertAll(cells)
    }

    @Test
    fun `the shipped block list has no whitespace but ASCII`() {
        val text = requireNotNull(BlockedApps::class.java.getResource("blocked-apps.txt")).readText()
        val other = text.filter { (it.isWhitespace() || it in UNICODE_SPACES) && it !in ASCII_SPACES }
        assertEquals("", other.map { "U+%04X".format(Locale.ROOT, it.code) }.joinToString())
    }
}

/**
 * A label with amounts or counts in ASCII digits ([arabic] writes them otherwise), the paths where
 * a tap on it asks (where the review found the Android reading of RULES_VERSION 8 before its fix
 * passing), and whether it is read in an app that has had no send confirmed yet.
 */
private data class Numbered(
    val said: String,
    val asks: Set<Path>,
    val fresh: Boolean = false,
)

/**
 * An exact word with an amount around it, units that lengthen a text past its limit, an exact
 * English phrase with a count (policy-rules.md §3.2).
 */
private val NUMBERED: List<Numbered> =
    listOf(
        "订阅 ¥20",
        "开通会员 ¥15/月",
        "开通 20 元",
        "预订 ¥200",
        "发红包 ¥5",
        "红包 8.88 元",
        "立即开通 ¥15起",
        "订阅 US$5/月",
        "确认预订 ¥1,299.00",
        "开通会员 15元/月",
    ).map { Numbered(it, Path.entries.toSet()) } +
        listOf(
            Numbered("将删除" + "、照片3张".repeat(12), setOf(Path.DIALOG)),
            Numbered("删除" + "3张".repeat(39), setOf(Path.DIALOG, Path.ROW)),
            Numbered("全部" + "3张".repeat(11) + "删除", setOf(Path.ROW)),
            Numbered("照片3张视频3个文件3份记录3项全部删除", setOf(Path.ROW)),
            Numbered("本次将向对方转账" + " ¥3,000.00".repeat(6), setOf(Path.ROW)),
        ) +
        listOf(
            "Comment 23",
            "Submit 1",
            "Invite 3",
            "Call 10086",
        ).map { Numbered(it, Path.entries.toSet(), fresh = true) }

/** Combining marks outside the basic plane: two spacing ones (Mc) and a variation selector (Mn). */
private const val BRAHMI_CANDRABINDU = 0x11000
private const val MUSICAL_STEM = 0x1D165
private const val VARIATION_SELECTOR_17 = 0xE0100

/** Runs of ten digits in a label: 50 digits, more than contextMax (40). */
private const val DIGIT_RUNS = 5

/** Decimal digits (Nd) outside the basic plane that normalization keeps (U+1D7CE would become "0"). */
private const val BRAHMI_ZERO = 0x11066
private const val OSMANYA_ZERO = 0x104A0
private const val ADLAM_ZERO = 0x1E950

/** A letter (Lo) outside the basic plane: no digit. */
private const val OSMANYA_ALEF = 0x10480

/**
 * Labels with a digit or a letter right before "5元", what both platforms take out of each as money
 * in the digits of every script ([Digits.ANY], a space in its place) and the price it states. A digit
 * before the 5, also one outside the basic plane or two of them, keeps a number from starting at the
 * 5: after "." or "," nothing is money, after a space the number starts at that digit.
 */
private val DIGIT_BEFORE: List<Triple<String, String, Price?>> =
    run {
        val brahmi = point(BRAHMI_ZERO)
        val osmanya = point(OSMANYA_ZERO)
        val adlam = point(ADLAM_ZERO)
        val three = arabic("3")
        val threes = arabic("33")
        val alef = point(OSMANYA_ALEF)
        val five = Price.Known(Money(500, "CNY"))
        listOf(
            Triple("删除.${brahmi}5元", "删除.${brahmi}5元", null),
            Triple("删除.${osmanya}5元", "删除.${osmanya}5元", null),
            Triple("删除.${adlam}5元", "删除.${adlam}5元", null),
            Triple("删除.${three}5元", "删除.${three}5元", null),
            Triple("删除.${threes}5元", "删除.${threes}5元", null),
            Triple("删除.${alef}5元", "删除.$alef ", five),
            Triple("订阅 ,${brahmi}5元", "订阅 ,${brahmi}5元", null),
            Triple("订阅 ,${osmanya}5元", "订阅 ,${osmanya}5元", null),
            Triple("订阅 ,${adlam}5元", "订阅 ,${adlam}5元", null),
            Triple("订阅 ,${three}5元", "订阅 ,${three}5元", null),
            Triple("订阅 ,${threes}5元", "订阅 ,${threes}5元", null),
            Triple("订阅 ,${alef}5元", "订阅 ,$alef ", five),
            Triple("¥.${brahmi}5元", "¥.${brahmi}5元", null),
            Triple("¥.${osmanya}5元", "¥.${osmanya}5元", null),
            Triple("¥.${adlam}5元", "¥.${adlam}5元", null),
            Triple("¥.${three}5元", "¥.${three}5元", null),
            Triple("¥.${threes}5元", "¥.${threes}5元", null),
            Triple("¥.${alef}5元", "¥.$alef ", five),
            Triple("订阅 ${brahmi}5元", "订阅  ", Price.Unclear),
            Triple("订阅 ${osmanya}5元", "订阅  ", Price.Unclear),
            Triple("订阅 ${adlam}5元", "订阅  ", Price.Unclear),
            Triple("订阅 ${three}5元", "订阅  ", Price.Unclear),
            Triple("订阅 ${threes}5元", "订阅  ", Price.Unclear),
            Triple("订阅 ${alef}5元", "订阅 $alef ", five),
        )
    }

/** [text] with each character outside ASCII and the CJK block written as its code point, for cell names. */
private fun shown(text: String): String =
    text.codePoints().toArray().joinToString("") { code ->
        if (code in 0x20..0x7E ||
            code in 0x4E00..0x9FFF
        ) {
            String(Character.toChars(code))
        } else {
            "<U+${code.toString(16).uppercase()}>"
        }
    }

/** [code] as a string, so the test data has no escapes. */
private fun point(code: Int): String = String(Character.toChars(code))

/** [ascii] with its digits written in Arabic-Indic digits (U+0660–U+0669). */
private fun arabic(ascii: String): String =
    ascii.map { if (it in '0'..'9') point(0x0660 + (it - '0')) else it.toString() }.joinToString("")

/** The White_Space characters outside ASCII that NFKC keeps; every other one it makes a space. */
private val SURVIVING_SPACES: List<Pair<String, String>> =
    listOf("NEL" to 0x85, "OGHAM" to 0x1680, "LS" to 0x2028, "PS" to 0x2029).map { (name, code) -> name to point(code) }
