package dev.phoneagent.app.setup

/**
 * A pairing code the user typed, normalized ([PairingInput.code]): six ASCII digits. Its
 * [toString] shows none of them, so a log line or an exception message that names it leaks
 * nothing (design §3.4).
 */
internal class PairingDigits(
    /** The six digits, only for the pairing itself: never logged, stored or put in an extra. */
    val digits: String,
) {
    init {
        // No input in the message: an uncaught exception's message is no place for a code.
        require(digits.length == PairingInput.CODE_LENGTH && digits.all { it in '0'..'9' }) {
            "a pairing code is ${PairingInput.CODE_LENGTH} ASCII digits"
        }
    }

    override fun toString(): String = "PairingDigits(******)"

    override fun equals(other: Any?): Boolean = other is PairingDigits && other.digits == digits

    override fun hashCode(): Int = digits.hashCode()
}

/**
 * What the user types to pair (design §3.4, §3.5): the code of the "Pair device with pairing code"
 * dialog, and, optionally, the port it shows. Spaces of any kind and dashes of any kind are
 * dropped, and full-width digits read as ASCII ones, as a code is often copied with them; nothing
 * else is accepted. A rejected input is `null`: what the user sees says what is expected, never
 * what they typed.
 */
internal object PairingInput {
    /** How many digits a pairing code has. */
    const val CODE_LENGTH: Int = 6

    /** The highest TCP port. */
    const val MAX_PORT: Int = 65_535

    /** [typed] as a pairing code, or `null` when it is not six digits once normalized. */
    fun code(typed: CharSequence): PairingDigits? =
        normalized(typed)?.takeIf { it.length == CODE_LENGTH }?.let(::PairingDigits)

    /** [typed] as a port, 1..[MAX_PORT], or `null` when it is no such number once normalized. */
    fun port(typed: CharSequence): Int? =
        normalized(typed)
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_PORT_DIGITS }
            ?.toInt()
            ?.takeIf { it in 1..MAX_PORT }

    /** [typed] as ASCII digits, spaces and dashes dropped; `null` when anything else is in it. */
    private fun normalized(typed: CharSequence): String? {
        val digits = StringBuilder(typed.length)
        for (char in typed) {
            when {
                char in '0'..'9' -> digits.append(char)

                char in FULL_WIDTH_ZERO..FULL_WIDTH_NINE -> digits.append('0' + (char - FULL_WIDTH_ZERO))

                // Kotlin's whitespace: Java's, and Unicode's space separators (no-break, ideographic…).
                char.isWhitespace() -> Unit

                isDash(char) -> Unit

                else -> return null
            }
        }
        return digits.toString()
    }

    /** A dash of any kind: Unicode's dash punctuation (hyphens, en and em dashes…) and the minus sign. */
    private fun isDash(char: Char): Boolean =
        Character.getType(char) == Character.DASH_PUNCTUATION.toInt() || char == MINUS_SIGN

    private const val FULL_WIDTH_ZERO = '０'
    private const val FULL_WIDTH_NINE = '９'
    private const val MINUS_SIGN = '−'
    private const val MAX_PORT_DIGITS = 5
}
