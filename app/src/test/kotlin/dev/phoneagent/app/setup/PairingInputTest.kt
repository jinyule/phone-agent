package dev.phoneagent.app.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** Each rule of the normalization has its own cell (design §10.2), built from code points. */
class PairingInputTest {
    @Test
    fun `six ASCII digits are the code as they are`() {
        assertEquals("123456", PairingInput.code("123456")?.digits)
        assertEquals("000000", PairingInput.code("000000")?.digits)
    }

    @Test
    fun `full-width digits read as ASCII ones`() {
        val fullWidth = (0..9).joinToString("") { chars(FULL_WIDTH_ZERO + it) }
        assertRows(
            listOf(
                Triple("all six", PairingInput.code(fullWidth.take(6))?.digits, "012345"),
                Triple("the other four", PairingInput.code(fullWidth.drop(4))?.digits, "456789"),
                Triple("mixed with ASCII", PairingInput.code("12" + fullWidth.substring(3, 7))?.digits, "123456"),
            ),
        )
    }

    @Test
    fun `spaces of every kind are dropped`() {
        val spaces =
            listOf(
                "space" to " ",
                "tab" to "\t",
                "line feed" to "\n",
                "no-break space" to chars(NO_BREAK_SPACE),
                "ideographic space" to chars(IDEOGRAPHIC_SPACE),
                "thin space" to chars(THIN_SPACE),
            )
        assertRows(
            spaces.map { (label, space) ->
                Triple(label, PairingInput.code("${space}123${space}456$space")?.digits, "123456")
            },
        )
    }

    @Test
    fun `dashes of every kind are dropped`() {
        val dashes =
            listOf(
                "hyphen-minus" to "-",
                "hyphen" to chars(HYPHEN),
                "non-breaking hyphen" to chars(NON_BREAKING_HYPHEN),
                "en dash" to chars(EN_DASH),
                "em dash" to chars(EM_DASH),
                "minus sign" to chars(MINUS_SIGN),
                "full-width hyphen-minus" to chars(FULL_WIDTH_HYPHEN_MINUS),
            )
        assertRows(
            dashes.map { (label, dash) -> Triple(label, PairingInput.code("123${dash}456")?.digits, "123456") },
        )
    }

    @Test
    fun `anything but six digits once normalized is no code`() {
        val rejected =
            listOf(
                "five digits" to "12345",
                "seven digits" to "1234567",
                "empty" to "",
                "only spaces and dashes" to " - ",
                "a letter" to "12345a",
                "a dot" to "123.456",
                "a plus" to "+123456",
                "Arabic-Indic digits" to (0..5).joinToString("") { chars(ARABIC_INDIC_ZERO + it) },
                "a zero-width space" to "123${chars(ZERO_WIDTH_SPACE)}456",
            )
        // Refused as null, not by throwing: a row that throws is a row that fails.
        assertRows(
            rejected.map { (label, typed) ->
                Triple(label, runCatching { PairingInput.code(typed) }, Result.success(null))
            },
        )
    }

    @Test
    fun `a code shows none of its digits, and a bad one is refused without them`() {
        val code = checkNotNull(PairingInput.code("482913"))
        assertFalse(code.toString().contains("482913"))
        assertEquals("PairingDigits(******)", code.toString())
        val refused = assertThrows(IllegalArgumentException::class.java) { PairingDigits("48291") }
        assertFalse(checkNotNull(refused.message).contains("48291"))
    }

    @Test
    fun `a port is 1 to 65535, normalized like a code`() {
        val fullWidth = chars(FULL_WIDTH_ZERO + 3) + chars(FULL_WIDTH_ZERO + 7)
        assertRows(
            listOf(
                Triple("plain", PairingInput.port("37123"), 37_123),
                Triple("the lowest", PairingInput.port("1"), 1),
                Triple("the highest", PairingInput.port("65535"), 65_535),
                Triple("full-width digits", PairingInput.port(fullWidth), 37),
                Triple("padded", PairingInput.port(" 4${chars(IDEOGRAPHIC_SPACE)}2 "), 42),
                Triple("zero", PairingInput.port("0"), null),
                Triple("past the highest", PairingInput.port("65536"), null),
                Triple("too many digits", PairingInput.port("100000"), null),
                Triple("empty", PairingInput.port(""), null),
                Triple("an address with it", PairingInput.port("192.168.1.2:37123"), null),
            ),
        )
        assertNull(PairingInput.port("4a"))
    }

    @Test
    fun `a port with more digits than a number holds is no port, and does not throw`() {
        assertRows(
            listOf(
                Triple("eleven digits", runCatching { PairingInput.port("99999999999") }, Result.success(null)),
                Triple("a thousand digits", runCatching { PairingInput.port("4".repeat(1_000)) }, Result.success(null)),
            ),
        )
    }

    private fun chars(codePoint: Int): String = String(Character.toChars(codePoint))

    private companion object {
        const val FULL_WIDTH_ZERO = 0xFF10
        const val ARABIC_INDIC_ZERO = 0x0660
        const val NO_BREAK_SPACE = 0x00A0
        const val IDEOGRAPHIC_SPACE = 0x3000
        const val THIN_SPACE = 0x2009
        const val ZERO_WIDTH_SPACE = 0x200B
        const val HYPHEN = 0x2010
        const val NON_BREAKING_HYPHEN = 0x2011
        const val EN_DASH = 0x2013
        const val EM_DASH = 0x2014
        const val MINUS_SIGN = 0x2212
        const val FULL_WIDTH_HYPHEN_MINUS = 0xFF0D
    }
}
