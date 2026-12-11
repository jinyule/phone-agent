package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.security.SecureRandom
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What one sign-in attempt is for. */
internal sealed interface SignInMode {
    /** A first registration under a free ref. */
    data object New : SignInMode

    /** A first registration again, with the client an earlier attempt of the same page was issued. */
    class Retry(
        val clientId: ClientId,
    ) : SignInMode

    /** Signing in again to the registration under the ref; [consent] asks for the consent screen again. */
    class Again(
        val consent: Boolean,
    ) : SignInMode
}

/** What an attempt came to, and the client id it was issued for a new registration that did not complete. */
internal class Attempted(
    val result: SignInResult,
    val unfinished: ClientId? = null,
)

/** Runs one sign-in attempt ([SignInFlow]); a port so [SignInPage] can be tested alone. */
internal fun interface SignInAttempts {
    suspend fun attempt(
        ref: SecretRef,
        mode: SignInMode,
        browser: BrowserOpener,
        page: CallbackPage,
    ): Attempted
}

/** Limits of a sign-in: the callback's ([LoopbackLimits]) and the ID token check's. */
internal class SignInLimits(
    val loopback: LoopbackLimits = LoopbackLimits(),
    val verify: Duration = 30.seconds,
) {
    init {
        require(verify.isPositive()) { "the ID token check limit must be positive" }
    }
}

/**
 * One authorization attempt (registration and sign-in, steps 1 to 5): host id, fresh attempt
 * secrets, the loopback listener first, then the browser; on a code, the exchange, the ID token
 * check (the attempt's nonce) and the commit run in [scope], so a caller that stops waiting stops
 * them only before the commit's first write ([CommitClaim]), from the moment it is cancelled:
 * tokens a stopped attempt got are revoked as best it can.
 */
@Suppress("LongParameterList") // Its ports, clocks, scope and limits, named at the one call site that builds it.
internal class SignInFlow(
    private val endpoints: ChatGptEndpoints,
    private val sessions: ChatGptSessions,
    private val tokens: TokenEndpoint,
    private val idTokens: IdTokenChecker,
    private val revoker: Revoker,
    private val hostIds: HostIds,
    private val random: SecureRandom,
    private val clock: WallClock,
    private val time: TimeSource.WithComparableMarks,
    private val listen: () -> CallbackListener,
    scope: CoroutineScope,
    private val limits: SignInLimits = SignInLimits(),
) : SignInAttempts {
    /** Where exchanges, checks and commits run: in [scope]; one that throws ends only itself. */
    private val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    override suspend fun attempt(
        ref: SecretRef,
        mode: SignInMode,
        browser: BrowserOpener,
        page: CallbackPage,
    ): Attempted {
        val hostId = hostIds.current()
        val authorization = authorization(ref, mode)
        return when {
            hostId == null -> Attempted(SignInResult.HOST_ID_UNAVAILABLE)
            authorization == null -> Attempted(SignInResult.NOT_NOW)
            else -> listened(Attempt(ref, mode, authorization, hostId), browser, page)
        }
    }

    private suspend fun authorization(
        ref: SecretRef,
        mode: SignInMode,
    ): Authorization? =
        when (mode) {
            is SignInMode.New -> Authorization.NewRegistration
            is SignInMode.Retry -> Authorization.Returning(mode.clientId, null, null, consent = false)
            is SignInMode.Again -> sessions.returning(ref, mode.consent)
        }

    private suspend fun listened(
        attempt: Attempt,
        browser: BrowserOpener,
        page: CallbackPage,
    ): Attempted {
        val listener =
            try {
                listen()
            } catch (ignoredNoPort: IOException) {
                // No loopback port to listen on: nothing was sent anywhere.
                return Attempted(SignInResult.NO_LOOPBACK)
            }
        val secrets = AttemptSecrets.fresh(random)
        val authorization = attempt.authorization
        val expectation = CallbackExpectation(secrets.state, authorization)
        val server = LoopbackServer(listener, expectation, page, time, limits.loopback)
        val url = AuthorizeRequest(endpoints, authorization, attempt.hostId, server.redirectUri, secrets).url
        // Opening the browser takes from the attempt's time, as waiting for the callback does.
        val outcome =
            try {
                when (withTimeoutOrNull(server.left()) { browser.open(url) }) {
                    true -> server.await()
                    false -> null
                    null -> CallbackOutcome.Expired
                }
            } finally {
                listener.close()
            }
        val result = (outcome as? CallbackOutcome.Answered)?.result
        return when {
            outcome == null -> Attempted(SignInResult.NO_BROWSER)
            result == null -> Attempted(SignInResult.TIMED_OUT)
            result is CallbackResult.Denied -> Attempted(SignInResult.DENIED)
            else -> exchanged(attempt, Callback(result as CallbackResult.Authorized, secrets, server.redirectUri))
        }
    }

    /**
     * Exchange, check and commit in [work]; the caller only waits, and its cancel stops the commit
     * ([CommitClaim]). A caller whose context has no Job cannot cancel, so nothing stops its commit.
     */
    private suspend fun exchanged(
        attempt: Attempt,
        callback: Callback,
    ): Attempted {
        val claim = CommitClaim(currentCoroutineContext()[Job] ?: Job())
        val result = work.async { finished(attempt, callback, claim) }.await()
        return Attempted(result, callback.clientId.takeIf { attempt.mode !is SignInMode.Again && !result.signedIn })
    }

    private suspend fun finished(
        attempt: Attempt,
        callback: Callback,
        claim: CommitClaim,
    ): SignInResult {
        val reply = tokens.exchange(callback.code, callback.clientId, callback.redirectUri, callback.secrets.verifier)
        return when (reply) {
            TokenReply.NotSent -> SignInResult.NETWORK
            TokenReply.Unknown -> SignInResult.FAILED
            is TokenReply.Refused -> refused(reply.code)
            is TokenReply.Granted -> granted(attempt, callback, reply.grant, claim)
        }
    }

    /**
     * Saves the sign-in [grant] brought, when its ID token checks out and the caller still waits as
     * the first write begins ([CommitClaim]); otherwise its refresh token is revoked as best it can.
     */
    private suspend fun granted(
        attempt: Attempt,
        callback: Callback,
        grant: Grant,
        claim: CommitClaim,
    ): SignInResult {
        val record = verified(callback, grant, clock.nowMs())
        val returning = attempt.mode is SignInMode.Again
        val commit = record?.let { sessions.commit(attempt.ref, it, returning, claim) }
        if (commit != Commit.DONE) revoker.revoked(callback.clientId, grant.refreshToken)
        return when {
            record == null -> SignInResult.FAILED
            commit == Commit.DONE -> if (record.tokens.plan) SignInResult.SIGNED_IN else SignInResult.PLAN_DISABLED
            commit == Commit.OTHER_ACCOUNT -> SignInResult.OTHER_ACCOUNT
            commit == Commit.SAVE_FAILED -> SignInResult.SAVE_FAILED
            else -> SignInResult.NOT_NOW
        }
    }

    /**
     * The record of [grant] when it brought an ID token that checks out for the attempt (its
     * nonce) within [SignInLimits.verify] and its tokens fit a record ([fits]); the lifetime counts
     * from [now] on the device's clock, and a grant that names no scope has the ones asked for.
     */
    private suspend fun verified(
        callback: Callback,
        grant: Grant,
        now: Long,
    ): SessionRecord.SignedIn? {
        val context = IdTokenContext.Exchange(callback.clientId, callback.secrets.nonce)
        val nowS = Math.floorDiv(now, MS_PER_S)
        val check =
            grant.idToken?.let { token ->
                withTimeoutOrNull(limits.verify) { idTokens.verify(token, grant.accessToken, context, nowS) }
            }
        val claims = (check as? IdTokenCheck.Valid)?.claims
        return claims
            ?.let {
                val registration =
                    Registration(
                        issuer = endpoints.issuer,
                        clientId = callback.clientId,
                        subject = it.subject,
                        email = it.email,
                        emailVerified = it.emailVerified,
                        nonce = context.nonce,
                        authTime = it.authTime,
                        createdAtMs = now,
                    )
                val tokens =
                    TokenSet(
                        accessToken = grant.accessToken,
                        refreshToken = grant.refreshToken,
                        idToken = grant.idToken,
                        expiresAtMs = later(now, grant.expiresInS * MS_PER_S),
                        issuedAtMs = now,
                        scopes = grant.scopes ?: REQUESTED_SCOPES,
                    )
                SessionRecord.SignedIn(registration, tokens)
            }?.takeIf { it.fits() }
    }
}

/** One attempt: the ref it signs in under, what for, how it authorizes, and this install's host id. */
private class Attempt(
    val ref: SecretRef,
    val mode: SignInMode,
    val authorization: Authorization,
    val hostId: HostId,
)

/** The code a callback brought, with what exchanging it needs. */
private class Callback(
    authorized: CallbackResult.Authorized,
    val secrets: AttemptSecrets,
    val redirectUri: String,
) {
    val code: String = authorized.code
    val clientId: ClientId = authorized.clientId
}

/** What a refused exchange came to: the code itself refused (used, expired, not this attempt's), or anything else. */
private fun refused(code: String): SignInResult =
    if (code == "invalid_grant") SignInResult.CODE_REJECTED else SignInResult.FAILED

private val REQUESTED_SCOPES: Set<String> = ChatGptEndpoints.SCOPES.split(' ').toSet()
