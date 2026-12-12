package dev.phoneagent.app.adapters.screen

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val ALGORITHM = "HmacSHA256"
private const val KEY_BYTES = 32
private const val DIGEST_BYTES = 16
private const val HEX = "0123456789abcdef"
private const val BYTE_MASK = 0xff
private const val NIBBLE_MASK = 0x0f
private const val NIBBLE_BITS = 4

/**
 * Digests of the whole texts a screen port cut ([dev.phoneagent.core.ports.ScreenSnapshot.cut]):
 * HMAC-SHA256 of the text's UTF-8 bytes, its first 128 bits in lowercase hex, keyed with [key].
 * The same text has the same digest under one key; under another it differs. One port has one
 * ([random], made with it), held in its memory alone: the key is not logged, written or sent, and
 * this class does not print it.
 */
internal class TextDigests(
    key: ByteArray,
) {
    private val key = SecretKeySpec(key.copyOf(), ALGORITHM)

    /** The digest of [text]. */
    fun of(text: String): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(key)
        val digest = mac.doFinal(text.toByteArray(Charsets.UTF_8))
        return buildString(DIGEST_BYTES * 2) {
            for (i in 0 until DIGEST_BYTES) {
                val byte = digest[i].toInt() and BYTE_MASK
                append(HEX[byte ushr NIBBLE_BITS]).append(HEX[byte and NIBBLE_MASK])
            }
        }
    }

    /** Never the key. */
    override fun toString(): String = "TextDigests"

    companion object {
        /** Digests under a fresh random key of 32 bytes. */
        fun random(): TextDigests = TextDigests(ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes))
    }
}
