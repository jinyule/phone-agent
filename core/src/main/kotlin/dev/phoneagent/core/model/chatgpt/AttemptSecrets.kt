package dev.phoneagent.core.model.chatgpt

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The fresh random values of one authorization attempt (registration and sign-in, step 2):
 * [state] binds the callback to the attempt, [nonce] the ID token, [verifier] the code exchange
 * (PKCE, RFC 7636 §4.1). Each is [RANDOM_BYTES] bytes drawn from the random source the attempt
 * was given, as base64url without padding: 43 characters. `toString` shows none of them.
 */
internal class AttemptSecrets private constructor(
    val state: String,
    val nonce: String,
    val verifier: String,
) {
    /** The `S256` challenge of [verifier] ([s256]). */
    val challenge: String get() = s256(verifier)

    override fun toString(): String = "AttemptSecrets(***)"

    companion object {
        /** Three independent draws from [random]: state, then nonce, then verifier. */
        fun fresh(random: SecureRandom): AttemptSecrets = AttemptSecrets(draw(random), draw(random), draw(random))

        private fun draw(random: SecureRandom): String {
            val bytes = ByteArray(RANDOM_BYTES)
            random.nextBytes(bytes)
            return BASE64URL.encodeToString(bytes)
        }
    }
}

/**
 * The PKCE `S256` challenge of [verifier] (RFC 7636 §4.2): the SHA-256 of its ASCII bytes, as
 * base64url without padding.
 */
internal fun s256(verifier: String): String =
    BASE64URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

/** Base64url without padding (RFC 4648 §5), as OAuth and JOSE write it. */
internal val BASE64URL: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

/** Random bytes per attempt value: 256 bits, so a verifier has the 43 characters RFC 7636 asks at least. */
internal const val RANDOM_BYTES = 32
