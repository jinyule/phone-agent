package dev.phoneagent.eval.harness

import dev.phoneagent.core.protocol.http.TokenDigest
import dev.phoneagent.eval.mcp.Secret
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

/**
 * The token the harness pairs the phone's tool server with, made in memory for one batch: 32
 * random bytes in unpadded base64url, as the phone's own tokens are ([TokenDigest]). It is never
 * written or printed; the phone gets only its [digest].
 */
internal class McpToken private constructor(
    /** The token, for `Authorization: Bearer`. */
    val secret: Secret,
) {
    /** The SHA-256 of the token's ASCII bytes in lower-case hex: what `pair` takes. */
    val digest: String get() = HexFormat.of().formatHex(TokenDigest.digestOf(secret.reveal()))

    companion object {
        /** A new token from [random]. */
        fun create(random: SecureRandom = SecureRandom()): McpToken {
            val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
            return McpToken(Secret(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)))
        }

        private const val TOKEN_BYTES = 32
    }
}
