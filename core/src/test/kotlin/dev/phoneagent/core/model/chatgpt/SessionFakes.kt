package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.fail
import java.io.IOException

/** A vault in memory: what was written, in order, and failures on demand. */
internal class FakeVault : ChatGptVault {
    private val records = HashMap<SecretRef, ByteArray>()

    /** Every record written, decoded, in order. */
    val written = mutableListOf<SessionRecord>()

    /** Fail this many of the next writes. */
    var failWrites = 0

    /** Thrown by every read while set. */
    var readFailure: IOException? = null

    /** Thrown by every delete while set. */
    var deleteFailure: IOException? = null
    var reads = 0

    override suspend fun read(ref: SecretRef): ByteArray? {
        reads += 1
        readFailure?.let { throw it }
        return records[ref]?.copyOf()
    }

    override suspend fun write(
        ref: SecretRef,
        record: ByteArray,
    ) {
        if (failWrites > 0) {
            failWrites -= 1
            throw IOException("test: write refused")
        }
        records[ref] = record.copyOf()
        written += checkNotNull(decodedRecord(record)) { "wrote a record it cannot read back" }
    }

    override suspend fun delete(ref: SecretRef) {
        deleteFailure?.let { throw it }
        records.remove(ref)
    }

    fun put(
        ref: SecretRef,
        record: SessionRecord,
    ) {
        records[ref] = record.encoded()
    }

    fun putBytes(
        ref: SecretRef,
        bytes: ByteArray,
    ) {
        records[ref] = bytes
    }

    fun has(ref: SecretRef): Boolean = ref in records

    fun record(ref: SecretRef): SessionRecord? = records[ref]?.let(::decodedRecord)
}

/** A token endpoint that answers from queues and records what was sent. */
internal class FakeTokens : TokenEndpoint {
    val refreshReplies = ArrayDeque<suspend () -> TokenReply>()
    val revokeReplies = ArrayDeque<suspend () -> Revoked>()
    val exchangeReplies = ArrayDeque<suspend () -> TokenReply>()

    /** Refresh tokens refreshed with, in order. */
    val refreshed = mutableListOf<String>()

    /** Refresh tokens revoked, in order. */
    val revoked = mutableListOf<String>()
    val clientIds = mutableListOf<ClientId>()
    val exchanges = mutableListOf<List<String>>()

    override suspend fun exchange(
        code: String,
        clientId: ClientId,
        redirectUri: String,
        verifier: String,
    ): TokenReply {
        exchanges += listOf(code, clientId.value, redirectUri, verifier)
        return exchangeReplies.removeFirst()()
    }

    override suspend fun refresh(
        clientId: ClientId,
        refreshToken: String,
    ): TokenReply {
        refreshed += refreshToken
        clientIds += clientId
        // A call past the queue is recorded above and fails the test where it was made.
        return refreshReplies.removeFirstOrNull()?.invoke() ?: fail("no refresh reply queued")
    }

    override suspend fun revoke(
        url: HttpUrl,
        clientId: ClientId,
        refreshToken: String,
    ): Revoked {
        revoked += refreshToken
        clientIds += clientId
        // A call past the queue is recorded above and refused, for the test's assertions to catch.
        return revokeReplies.removeFirstOrNull()?.invoke() ?: Revoked.REFUSED
    }
}

internal const val NOW_MS: Long = 1_800_000_000_000
internal val TEST_CLIENT: ClientId = checkNotNull(ClientId.parse("oaiapp_test-client"))
internal val REVOKE_URL: HttpUrl = "https://auth.example.test/oauth/revoke".toHttpUrl()
internal val PLAN_SCOPES: Set<String> = setOf("openid", "offline_access", ChatGptEndpoints.PLAN_SCOPE)

internal val TEST_REGISTRATION: Registration =
    Registration(
        issuer = "https://auth.example.test",
        clientId = TEST_CLIENT,
        subject = "user-test-1",
        email = "someone@example.test",
        emailVerified = true,
        nonce = "nonce-test-1",
        authTime = NOW_MS / 1000 - 600,
        createdAtMs = NOW_MS - 86_400_000,
    )

/** Tokens numbered [n], issued at [issuedAtMs] for [lifetimeS] seconds. */
internal fun testTokens(
    n: Int,
    issuedAtMs: Long = NOW_MS - 60_000,
    lifetimeS: Long = 3600,
    scopes: Set<String> = PLAN_SCOPES,
): TokenSet =
    TokenSet("test-access-$n", "test-refresh-$n", "test-id-$n", issuedAtMs + lifetimeS * 1000, issuedAtMs, scopes)

internal fun signedIn(
    n: Int,
    issuedAtMs: Long = NOW_MS - 60_000,
    lifetimeS: Long = 3600,
    scopes: Set<String> = PLAN_SCOPES,
): SessionRecord.SignedIn = SessionRecord.SignedIn(TEST_REGISTRATION, testTokens(n, issuedAtMs, lifetimeS, scopes))

/** A refresh grant numbered [n]. */
internal fun granted(
    n: Int,
    lifetimeS: Long = 3600,
    scopes: Set<String>? = null,
    idToken: String? = null,
): TokenReply = TokenReply.Granted(Grant("test-access-$n", "test-refresh-$n", idToken, lifetimeS, scopes))

/** A failure no port is expected to throw. */
internal class BrokenEndpoint : RuntimeException("test: endpoint broke")

/** The [BrokenEndpoint] [block] throws, or `null`. */
internal suspend fun broken(block: suspend () -> Unit): BrokenEndpoint? =
    try {
        block()
        null
    } catch (expected: BrokenEndpoint) {
        expected
    }

/** The [ModelError] [block] throws, checked to show no token. */
internal suspend fun failure(block: suspend () -> Unit): ModelError {
    val error =
        try {
            block()
            null
        } catch (expected: ModelError) {
            expected
        }
    if (error == null) fail("no ModelError")
    assertFalse(error.message.orEmpty().contains("test-"), "an error shows a token: ${error.message}")
    return error
}
