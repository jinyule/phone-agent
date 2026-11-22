package dev.phoneagent.core.model.chatgpt

internal const val NOW_MS: Long = 1_800_000_000_000
internal val TEST_CLIENT: ClientId = checkNotNull(ClientId.parse("oaiapp_test-client"))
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
