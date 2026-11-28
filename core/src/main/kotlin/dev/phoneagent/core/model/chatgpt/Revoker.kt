package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Limits of [ChatGptSessions], checked when made. Renewal starts [renewBefore] the access token
 * expires, or half its lifetime before when that is shorter (a 60 s token is not renewed on every
 * request). After a renewal that kept the tokens (not sent, refused, rate limited), none starts
 * again for [renewRetry], or for as long as a 429 asked, kept within [renewRetry] to
 * [renewRetryMax]. An ID token a refresh brings is checked within [verify], or counts as not
 * checked. A renewed or signed-in record is written up to [saveAttempts] times. Revocation: up to
 * [revokeAttempts] POSTs with [revokePauses] between them, each at most [revokeCall], all of it
 * (discovery included) within [revokeTotal]; the last POST gets what is left.
 */
@Suppress("LongParameterList") // Every limit has a default and is named where it is changed.
internal class SessionLimits(
    val renewBefore: Duration = 5.minutes,
    val renewRetry: Duration = 30.seconds,
    val renewRetryMax: Duration = 10.minutes,
    val verify: Duration = 30.seconds,
    val saveAttempts: Int = 3,
    val revokeAttempts: Int = 3,
    val revokePauses: List<Duration> = listOf(1.seconds, 2.seconds),
    val revokeCall: Duration = 10.seconds,
    val revokeTotal: Duration = 30.seconds,
) {
    init {
        require(renewBefore.isPositive() && verify.isPositive()) { "renewal limits must be positive" }
        require(renewRetry.isPositive() && renewRetry <= renewRetryMax) {
            "the pause after a kept renewal must be positive, and no longer than its most"
        }
        require(saveAttempts > 0 && revokeAttempts > 0) { "attempts must be positive" }
        require(revokePauses.size == revokeAttempts - 1 && revokePauses.none { it.isNegative() }) {
            "one pause, not negative, between each two revocation POSTs"
        }
        require(revokeCall.isPositive() && revokeTotal.isPositive()) { "revocation limits must be positive" }
    }
}

/**
 * Revokes a refresh token at the discovered endpoint within [SessionLimits]. A 200 confirms
 * it; any other answer but a 5xx is final; a 5xx, no answer or a POST past its limit is tried
 * again while attempts and time are left.
 */
internal class Revoker(
    private val tokens: TokenEndpoint,
    private val revocation: RevocationLookup,
    private val time: TimeSource.WithComparableMarks,
    private val limits: SessionLimits,
) {
    /** Whether the server confirmed revoking [refreshToken] of [clientId]. */
    suspend fun revoked(
        clientId: ClientId,
        refreshToken: String,
    ): Boolean {
        val started = time.markNow()
        return withTimeoutOrNull(limits.revokeTotal) {
            revocation.revocationEndpoint()?.let { url ->
                posted(started) { tokens.revoke(url, clientId, refreshToken) }
            }
        } == Revoked.CONFIRMED
    }

    private suspend fun posted(
        started: ComparableTimeMark,
        post: suspend () -> Revoked,
    ): Revoked {
        var result = Revoked.FAILED
        var sent = 0
        while (result == Revoked.FAILED && sent < limits.revokeAttempts) {
            if (sent > 0) delay(limits.revokePauses[sent - 1])
            val left = limits.revokeTotal - started.elapsedNow()
            result = withTimeoutOrNull(minOf(limits.revokeCall, left)) { post() } ?: Revoked.FAILED
            sent += 1
        }
        return result
    }
}
