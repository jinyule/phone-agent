package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.withTimeoutOrNull

/** What one refresh came to, before it is settled ([ChatGptSessions]). */
internal sealed interface Refreshed {
    /** The marker could not be written, so nothing was sent; the vault holds what it held. */
    data object NotStarted : Refreshed

    /** The old tokens hold ([record]); the caller gets [failure]. */
    class Kept(
        val record: SessionRecord.SignedIn,
        val failure: Failure,
    ) : Refreshed

    /** The sign-in ended ([record] holds no tokens). */
    class Ended(
        val record: SessionRecord.NeedsSignIn,
    ) : Refreshed

    /** New tokens that passed every check. */
    class Renewed(
        val record: SessionRecord.SignedIn,
    ) : Refreshed
}

/**
 * One refresh of a signed-in record: the [SessionRecord.Refreshing] marker
 * is written first, else nothing is sent; one POST; then only a reply proven not sent keeps the
 * old tokens without an answer. An answer the server may have acted on in an unknown way (no
 * answer, a 5xx, a body or ID token that fails a check) ends the sign-in: the tokens are set aside
 * and the user signs in again with the same client. An ID token that could not be checked is not
 * a failed check ([granted]).
 */
internal class Refresher(
    private val tokens: TokenEndpoint,
    private val idTokens: IdTokenChecker,
    private val clock: WallClock,
    private val limits: SessionLimits,
) {
    suspend fun refreshed(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
    ): Refreshed {
        if (!slot.persisted(SessionRecord.Refreshing(record.registration, record.tokens))) return Refreshed.NotStarted
        return when (val reply = tokens.refresh(record.registration.clientId, record.tokens.refreshToken)) {
            TokenReply.NotSent -> Refreshed.Kept(record, Failure.Fixed.NOT_SENT)
            TokenReply.Unknown -> ended(record, SignInReason.UNCERTAIN)
            is TokenReply.Refused -> refused(record, reply)
            is TokenReply.Granted -> granted(record, reply.grant)
        }
    }

    private fun refused(
        record: SessionRecord.SignedIn,
        reply: TokenReply.Refused,
    ): Refreshed =
        when {
            reply.code in ENDING_CODES -> ended(record, SignInReason.EXPIRED)
            reply.code == "invalid_client" -> Refreshed.Kept(record, Failure.Fixed.CLIENT)
            reply.status == TOO_MANY_REQUESTS -> Refreshed.Kept(record, Failure.RateLimited(reply.retryAfterMs))
            else -> Refreshed.Kept(record, Failure.Refused(reply.status))
        }

    /**
     * New tokens: lifetime from the device's clock at receipt (never the token's own claims), the
     * old scopes when the response named none, the old ID token when it brought none. An ID token
     * it brings is checked against the registration within [SessionLimits.verify]. When it fails
     * the check, the new tokens are not trusted and the sign-in ends (the old refresh token is
     * spent). When it could not be checked (no keys to be had, or out of time), the new tokens are
     * kept with the old ID token, the one last checked, and the next refresh checks again. It ends
     * too when the new tokens do not fit a record ([fits]): they cannot be kept.
     */
    private suspend fun granted(
        record: SessionRecord.SignedIn,
        grant: Grant,
    ): Refreshed {
        val now = clock.nowMs()
        val registration = record.registration
        val idToken = grant.idToken
        val context =
            IdTokenContext.Refresh(
                registration.clientId,
                registration.subject,
                registration.nonce,
                registration.authTime,
            )
        val check =
            idToken?.let {
                withTimeoutOrNull(
                    limits.verify,
                ) { idTokens.verify(it, grant.accessToken, context, Math.floorDiv(now, MS_PER_S)) }
                    ?: IdTokenCheck.Unchecked
            }
        val tokens =
            TokenSet(
                accessToken = grant.accessToken,
                refreshToken = grant.refreshToken,
                idToken = if (check is IdTokenCheck.Valid) idToken else record.tokens.idToken,
                expiresAtMs = later(now, grant.expiresInS * MS_PER_S),
                issuedAtMs = now,
                scopes = grant.scopes ?: record.tokens.scopes,
            )
        val renewed = SessionRecord.SignedIn(registration, tokens)
        return if (check !is IdTokenCheck.Invalid && renewed.fits()) {
            Refreshed.Renewed(renewed)
        } else {
            ended(record, SignInReason.UNCERTAIN)
        }
    }

    private fun ended(
        record: SessionRecord.SignedIn,
        reason: SignInReason,
    ): Refreshed = Refreshed.Ended(SessionRecord.NeedsSignIn(record.registration, reason))
}

/** [nowMs] plus [lifetimeMs], or [Long.MAX_VALUE] when that would overflow. */
internal fun later(
    nowMs: Long,
    lifetimeMs: Long,
): Long = if (nowMs > Long.MAX_VALUE - lifetimeMs) Long.MAX_VALUE else nowMs + lifetimeMs

/** Refresh error codes that end the sign-in (accounts and sessions, "Refreshing tokens"). */
internal val ENDING_CODES: Set<String> =
    setOf(
        "invalid_grant",
        "invalid_refresh_token",
        "token_expired",
        "refresh_token_expired",
        "refresh_token_invalidated",
        "refresh_token_reused",
    )

private const val TOO_MANY_REQUESTS = 429
