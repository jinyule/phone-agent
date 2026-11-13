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
    fun `the fold writes out each letter whose case folding is ASCII letters`() {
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
            )
        assertAll(cases.map { (text, folded) -> { assertEquals(folded, foldForLabels(text), text) } })
    }
}

/** A test card number (Luhn-valid, not issued), and what masking shows instead. */
private const val CARD = "6222021234567894"
private const val LABEL = "「疑似银行卡 尾号7894」"
private const val FULLWIDTH_A = 0xFF41
private const val CYRILLIC_O = 0x043E

private fun point(code: Int): String = String(Character.toChars(code))

private val LONG_S = point(0x17F)
private val KELVIN = point(0x212A)
private val SHARP_S = point(0xDF)
private val DOTTED_I = point(0x130)
private val ACUTE = point(0x301)
private val DOT_ABOVE = point(0x307)
private val E_ACUTE = point(0xE9)
private val LONG_S_T = point(0xFB05)
private val ST = point(0xFB06)
