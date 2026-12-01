package dev.phoneagent.core.screen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * Order labels and card words read the same on every platform (WP-ICU S1, N2, N4): lower case by
 * Locale.ROOT, ſ, ß and the Latin ligatures written out, case-sensitive ASCII regexes. Android
 * used to read them with ICU's case-insensitive matching and the JVM with ASCII case folding.
 */
class SensitiveNumbersLabelsTest {
    private fun mask(text: String) = SensitiveNumbers.mask(text)

    @Test
    fun `labels in any case of ASCII letters exempt their number`() {
        val kept = listOf("ORDER NO. $CARD", "Tracking Number: $CARD", "INVOICE ID $CARD", "Serial No $CARD")
        assertAll(kept.map { text -> { assertEquals(text, mask(text)) } })
    }

    @Test
    fun `long s and the Kelvin sign read as s and k, so their labels exempt the number`() {
        val kept = listOf("${LONG_S}erial no. $CARD", "trac${KELVIN}ing number $CARD")
        assertAll(kept.map { text -> { assertEquals(text, mask(text)) } })
    }

    @Test
    fun `a label after a letter or a combining mark is no label, so the number is masked`() {
        val masked =
            listOf(
                "iorder No. $CARD" to "iorder No. ",
                "${DOTTED_I}order No. $CARD" to "${DOTTED_I}order No. ",
                "e${ACUTE}order No. $CARD" to "e${ACUTE}order No. ",
                "Xtracking number $CARD" to "Xtracking number ",
            )
        assertAll(masked.map { (text, before) -> { assertEquals(before + LABEL, mask(text), text) } })
    }

    @Test
    fun `a combining mark of any kind before a label, also outside the basic plane, makes it no label`() {
        // A lookbehind on the JVM reads back one UTF-16 unit, ICU one code point: the check is in code.
        // "tracking number" fills the window, so a mark outside the basic plane before it is read whole.
        val labels = listOf("order No. ", "Tracking Number: ", "serial no ", "invoice id ")
        val masked =
            MARKS.flatMap { (name, mark) ->
                labels.map { label -> name to (point(mark) + label) }
            }
        assertAll(masked.map { (name, before) -> { assertEquals(before + LABEL, mask(before + CARD), name) } })
    }

    @Test
    fun `a character outside the basic plane that is no mark before a label leaves it a label`() {
        val kept =
            listOf(
                point(FACE),
                point(DESERET_LONG_I),
                point(DESERET_SMALL_LONG_I),
            ).map { "${it}order No. $CARD" }
        assertAll(kept.map { text -> { assertEquals(text, mask(text), text) } })
    }

    @Test
    fun `a Chinese label is one after any character, also an ASCII letter or a mark`() {
        val kept = listOf("x订单 $CARD", "XYZ单号: $CARD", "${point(BRAHMI_CANDRABINDU)}交易号 $CARD", "e${ACUTE}流水号 $CARD")
        assertAll(kept.map { text -> { assertEquals(text, mask(text), text) } })
    }

    @Test
    fun `a dotless i before a label is a letter to the JVM, so the label is no label and the number is masked`() {
        // The JVM's case-insensitive [a-z] held ı (U+0131); ICU's did not. The stricter reading wins.
        val labels = listOf("order No. ", "tracking number ", "serial no ", "invoice id ")
        val masked = labels.map { label -> "$DOTLESS_I$label$CARD" to "$DOTLESS_I$label$LABEL" }
        assertAll(masked.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `a label spelt with a dotted or dotless i is no label, so the number is masked`() {
        // Pinned: the JVM read İ and ı as i in labels, ICU did not; the stricter reading wins.
        val masked =
            listOf(
                "${DOTTED_I}nvoice No. $CARD" to "${DOTTED_I}nvoice No. $LABEL",
                "${DOTLESS_I}nvoice No. $CARD" to "${DOTLESS_I}nvoice No. $LABEL",
                "ser${DOTLESS_I}al no. $CARD" to "ser${DOTLESS_I}al no. $LABEL",
            )
        assertAll(masked.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `a precomposed letter before a label is neither ASCII nor a mark, so the label still exempts`() {
        // Unchanged: é (U+00E9) is no a-z and no combining mark, so the label starts after it.
        val text = "${E_ACUTE}order No. $CARD"
        assertEquals(text, mask(text))
    }

    @Test
    fun `lookalike letters outside ASCII make no label, so the number is masked`() {
        val fullwidth = "order".map { String(Character.toChars(it.code - 'a'.code + FULLWIDTH_A)) }.joinToString("")
        val cyrillic = point(CYRILLIC_O) + "rder"
        assertAll(
            { assertEquals("$fullwidth No. $LABEL", mask("$fullwidth No. $CARD"), "full-width") },
            { assertEquals("$cyrillic No. $LABEL", mask("$cyrillic No. $CARD"), "Cyrillic o") },
        )
    }

    @Test
    fun `card words in any case or written with ligatures or long s win over an order label`() {
        val masked =
            listOf(
                "Order No. $CARD VISA" to "Order No. $LABEL VISA",
                "MASTERCARD Order No. $CARD" to "MASTERCARD Order No. $LABEL",
                "ma${ST}ercard Order No. $CARD" to "ma${ST}ercard Order No. $LABEL",
                "ma${LONG_S_T}ercard Order No. $CARD" to "ma${LONG_S_T}ercard Order No. $LABEL",
                "vi${LONG_S}a Order No. $CARD" to "vi${LONG_S}a Order No. $LABEL",
            )
        assertAll(masked.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `a character written out as several letters right before a card word does not hide it`() {
        // ICU's case-insensitive [A-Za-z] held none of these, so the card word counted on Android
        // and on the JVM; written out ("ffcard") it must still count.
        val before = listOf(0xFB00, 0xFB01, 0xFB02, 0xFB03, 0xFB04, 0xFB05, 0xFB06, 0xDF, 0x1E9E).map(::point)
        val words = listOf("card", "visa", "VISA", "account", "ma${ST}ercard")
        val cells =
            before.flatMap { b ->
                words.map { w -> "$b$w Order No. $CARD" to "$b$w Order No. $LABEL" }
            }
        assertAll(cells.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `a letter right before a card word hides it, also one that is a single letter written another way`() {
        // ICU's case-insensitive [A-Za-z] held long s and the Kelvin sign: "ſcard" was no card word.
        // A word cannot start inside a character either: "ﬁban" holds no "iban" on any platform.
        val kept =
            listOf("discard", "${point(0xFB01)}ban", "Note ${point(0xFB01)}ban") +
                listOf(LONG_S, KELVIN).flatMap { b -> listOf("card", "visa", "account").map { w -> "$b$w" } }
        assertAll(kept.map { "$it Order No. $CARD" }.map { text -> { assertEquals(text, mask(text), text) } })
    }

    @Test
    fun `every ASCII letter right before a card word hides it`() {
        val kept = (('a'..'z') + ('A'..'Z')).map { "${it}card Order No. $CARD" }
        assertAll(kept.map { text -> { assertEquals(text, mask(text), text) } })
    }

    @Test
    fun `a character that is no single ASCII letter right before a card word does not hide it`() {
        // Next to the letters in ASCII (@ [ ` {), digits, the underscore, a precomposed letter, a
        // Chinese character: none was in the case-insensitive [A-Za-z] on either platform.
        val before = listOf("0", "9", "_", "@", "[", "`", "{", "-", E_ACUTE, "中")
        val cells = before.map { b -> "${b}card Order No. $CARD" to "${b}card Order No. $LABEL" }
        assertAll(cells.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `a dotted or dotless i inside a card word reads as i, so the card word wins over an order label`() {
        // The JVM's case-insensitive regexes read İ and ı as i; ICU's did not. The stricter reading wins.
        val words =
            listOf(
                "v${DOTLESS_I}sa",
                "V${DOTTED_I}SA",
                "deb${DOTLESS_I}t",
                "CRED${DOTTED_I}T",
                "un${DOTLESS_I}onpay",
                "${DOTLESS_I}ban",
                "${DOTTED_I}BAN",
            )
        val cells =
            words.flatMap { w ->
                listOf(
                    "$w Order No. $CARD" to "$w Order No. $LABEL",
                    "Order No. $CARD $w" to "Order No. $LABEL $w",
                )
            }
        assertAll(cells.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `a dotted or dotless i right before a card word does not hide it`() {
        // Pinned: ICU's case-insensitive [A-Za-z] held neither, so the card word counted on Android.
        val cells =
            listOf("${DOTTED_I}card", "${DOTLESS_I}card", "${DOTLESS_I}visa").map { w ->
                "$w Order No. $CARD" to "$w Order No. $LABEL"
            }
        assertAll(cells.map { (text, shown) -> { assertEquals(shown, mask(text), text) } })
    }

    @Test
    fun `ligatures before the number move nothing, the masked span is exactly the number`() {
        // A fold that writes ligatures out is longer than the text: no index of it is used.
        val ligatures = (0xFB00..0xFB06).joinToString("") { String(Character.toChars(it)) }
        val sharp = SHARP_S.repeat(4)
        assertAll(
            { assertEquals("ma${ST}ercard $ligatures $LABEL end", mask("ma${ST}ercard $ligatures $CARD end")) },
            { assertEquals("$ligatures$ligatures Order No. $CARD", mask("$ligatures$ligatures Order No. $CARD")) },
            { assertEquals("$ligatures $sharp Order No. $CARD", mask("$ligatures $sharp Order No. $CARD")) },
        )
    }

    @Test
    fun `the fold writes out each letter whose case folding is ASCII letters, code point by code point`() {
        val cases =
            listOf(
                SHARP_S to "ss",
                String(Character.toChars(0x1E9E)) to "ss",
                LONG_S to "s",
                KELVIN to "k",
                String(Character.toChars(0xFB00)) to "ff",
                String(Character.toChars(0xFB01)) to "fi",
                String(Character.toChars(0xFB02)) to "fl",
                String(Character.toChars(0xFB03)) to "ffi",
                String(Character.toChars(0xFB04)) to "ffl",
                LONG_S_T to "st",
                ST to "st",
                "Order No. 订单" to "order no. 订单",
                DOTTED_I to "i$DOT_ABOVE",
                // Outside the basic plane: DESERET CAPITAL LETTER LONG I and its small letter.
                "${point(0x10400)}card" to "${point(0x10428)}card",
            )
        assertAll(cases.map { (text, folded) -> { assertEquals(folded, Folded(text).text, text) } })
    }
}

/** A test card number (Luhn-valid, not issued), and what masking shows instead. */
private const val CARD = "6222021234567894"
private const val LABEL = "「疑似银行卡 尾号7894」"
private const val FULLWIDTH_A = 0xFF41
private const val CYRILLIC_O = 0x043E

private fun point(code: Int): String = String(Character.toChars(code))

/** BRAHMI SIGN CANDRABINDU, a spacing mark (Mc) outside the basic plane. */
private const val BRAHMI_CANDRABINDU = 0x11000

/** GRINNING FACE and DESERET CAPITAL and SMALL LETTER LONG I: outside the basic plane, no marks. */
private const val FACE = 0x1F600
private const val DESERET_LONG_I = 0x10400
private const val DESERET_SMALL_LONG_I = 0x10428

/** Combining marks of each kind (Mn, Mc, Me), in and outside the basic plane. */
private val MARKS: List<Pair<String, Int>> =
    listOf(
        "U+0301 Mn" to 0x0301,
        "U+E0100 Mn" to 0xE0100,
        "U+0903 Mc" to 0x0903,
        "U+11000 Mc" to BRAHMI_CANDRABINDU,
        "U+1D165 Mc" to 0x1D165,
        "U+20DD Me" to 0x20DD,
    )

private val LONG_S = point(0x17F)
private val KELVIN = point(0x212A)
private val SHARP_S = point(0xDF)
private val DOTTED_I = point(0x130)
private val DOTLESS_I = point(0x131)
private val ACUTE = point(0x301)
private val DOT_ABOVE = point(0x307)
private val E_ACUTE = point(0xE9)
private val LONG_S_T = point(0xFB05)
private val ST = point(0xFB06)
