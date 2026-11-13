package dev.phoneagent.core.protocol.http

import java.security.MessageDigest
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Whether a bearer token is the server's (D16). Only ever given a well-formed one ([TokenDigest.wellFormed]). */
public fun interface TokenVerifier {
    /** Whether [token] is the server's token. */
    public fun verify(token: String): Boolean
}

/**
 * The server's token known by its SHA-256 [digest] only (D16): the phone never stores the token.
 * A token is compared by its digest with [MessageDigest.isEqual], both 32 bytes, so the time taken
 * does not depend on where they differ.
 */
public class TokenDigest(
    digest: ByteArray,
) : TokenVerifier {
    private val digest = digest.copyOf()

    init {
        require(digest.size == DIGEST_BYTES) { "a SHA-256 digest has $DIGEST_BYTES bytes, got ${digest.size}" }
    }

    override fun verify(token: String): Boolean = MessageDigest.isEqual(digestOf(token), digest)

    /** The token format and its digest. */
    public companion object {
        /** A token is 32 random bytes in unpadded base64url: 43 characters. */
        public const val TOKEN_LENGTH: Int = 43

        private const val DIGEST_BYTES = 32

        /** Whether [token] has the token format: [TOKEN_LENGTH] base64url characters. */
        public fun wellFormed(token: String): Boolean =
            token.length == TOKEN_LENGTH &&
                token.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

        /** The SHA-256 of [token]'s ASCII bytes, as the phone stores it. */
        public fun digestOf(token: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII))
    }
}

/**
 * Failed authentications ([ToolServerConfig.AUTH_FAILURES] within [ToolServerConfig.AUTH_WINDOW_MS])
 * block every request for [ToolServerConfig.AUTH_BLOCK_MS] (design §5.3). Thread-safe.
 */
internal class AuthLimiter(
    private val time: TimeSource.WithComparableMarks,
) {
    private val failures = ArrayDeque<ComparableTimeMark>()
    private var blockedUntil: ComparableTimeMark? = null

    /** Whether requests are refused now. */
    @Synchronized
    fun blocked(): Boolean = blockedUntil?.hasNotPassedNow() == true

    /** Counts a failed authentication. */
    @Synchronized
    fun failed() {
        val now = time.markNow()
        failures.addLast(now)
        while (now - failures.first() >= WINDOW) failures.removeFirst()
        if (failures.size >= ToolServerConfig.AUTH_FAILURES) {
            blockedUntil = now + BLOCK
            failures.clear()
        }
    }
}

private val WINDOW = ToolServerConfig.AUTH_WINDOW_MS.milliseconds
private val BLOCK = ToolServerConfig.AUTH_BLOCK_MS.milliseconds
