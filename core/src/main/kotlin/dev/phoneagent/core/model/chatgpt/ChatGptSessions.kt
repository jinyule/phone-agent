package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/**
 * The process's ChatGPT sign-ins, one [SessionSlot] per session ref. Renewals, sign-outs,
 * deletions and commits run in [scope], so a caller that stops waiting stops nothing.
 *
 * - A token goes out only from a signed-in record with plan use that is on disk; never while a
 *   refresh marker is on disk, and never once a sign-out has begun.
 * - A refresh token is POSTed at most once. After a refresh that may have reached the server
 *   without a usable answer, its tokens are set aside and the user signs in again with the same
 *   client. Callers waiting on one renewal share its outcome.
 * - The current token, when a plan request last sent it before it ended with a 401 ([refused]),
 *   does not go out again: it is renewed first. This is kept in memory only.
 * - After a renewal that kept the tokens (not sent, `invalid_client`, 429, other refusals), none
 *   starts again for a while ([SessionLimits.renewRetry]). Meanwhile a token due only by its
 *   expiry still goes out until it expires, but not after `invalid_client`.
 * - Sign-out stops handing out first, waits for a running renewal, saves the sign-out, revokes the
 *   refresh token only when it is certainly the latest, then saves the result.
 */
@Suppress("LongParameterList") // Its ports, clocks, scope and limits, named at the call sites that build it.
public class ChatGptSessions internal constructor(
    private val vault: ChatGptVault,
    tokens: TokenEndpoint,
    idTokens: IdTokenChecker,
    revocation: RevocationLookup,
    clock: WallClock,
    time: TimeSource.WithComparableMarks,
    scope: CoroutineScope,
    limits: SessionLimits = SessionLimits(),
) {
    /** Where renewals, sign-outs, deletions and commits run: in [scope]; one that throws ends only itself. */
    private val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val slots = ConcurrentHashMap<SecretRef, SessionSlot>()
    private val issuer = TokenIssuer(Refresher(tokens, idTokens, clock, limits), clock, time, work, limits)
    private val signOuts = SignOuts(vault, Revoker(tokens, revocation, time, limits))
    private val commits = Commits(limits)

    private fun slot(ref: SecretRef): SessionSlot = slots.computeIfAbsent(ref) { SessionSlot(it, vault) }

    /**
     * The access token of [ref], for [dev.phoneagent.core.model.CredentialResolver.secret]: the
     * current one unless it is [rejected] or due, else a renewed one. Throws
     * [dev.phoneagent.core.model.ModelError] with fixed text when none can be had.
     */
    public suspend fun secret(
        ref: SecretRef,
        rejected: SecretValue?,
    ): SecretValue = issuer.issued(slot(ref), rejected)

    /**
     * For [dev.phoneagent.core.model.CredentialResolver.refused]: [value] is the token of [ref] a
     * plan request last sent before it ended with a 401. Taken only when [value] is the current
     * token of [ref] as this process last read or wrote it; then it does not go out again, and the
     * next [secret] renews it first (after any pause [SessionLimits.renewRetry] sets), until a
     * renewal brings new tokens. A refusal of any other value (an earlier token's, arriving late)
     * changes nothing, so it cannot undo a refusal of the current one. Kept in memory only: nothing
     * is read or written, and the sign-in does not end.
     */
    public suspend fun refused(
        ref: SecretRef,
        value: SecretValue,
    ) {
        val slot = slot(ref)
        slot.state.withLock {
            val current = slot.cached as? SessionRecord.SignedIn
            if (current != null && value.value == current.tokens.accessToken) slot.refused = value.value
        }
    }

    /** Signs [ref] out. From its start no token of [ref] goes out, whatever it comes to. */
    public suspend fun signOut(ref: SecretRef): SignOutResult {
        val slot = slot(ref)
        return work.async { slot.operations.withLock { signOuts.signedOut(slot) } }.await()
    }

    /** Signs [ref] out, then deletes its record; a record that is missing or lost is deleted at once. */
    public suspend fun delete(ref: SecretRef): Deletion {
        val slot = slot(ref)
        return work.async { slot.operations.withLock { signOuts.deleted(slot) } }.await()
    }

    /**
     * Saves that the first-use notice of plan use was shown for the registration under [ref]; it is
     * kept through sign-out and signing in again. `true` once saved (also when it was before);
     * `false` when there is no readable record or it could not be written.
     */
    public suspend fun markPlanNoticeShown(ref: SecretRef): Boolean {
        val slot = slot(ref)
        return work.async { slot.operations.withLock { commits.noticed(slot) } }.await()
    }

    /** Where [ref] stands, from what this process knows or else the vault; looking changes nothing. */
    public suspend fun status(ref: SecretRef): SessionStatus {
        val slot = slot(ref)
        return slot.state.withLock { statusOf(slot.latest(), slot.closing) }
    }

    /**
     * How to sign in again to the registration under [ref], or `null` when there is none to sign in
     * again to now (missing, unreadable, lost or signing out). The ID token goes as a hint only
     * while the record is signed in with one; the email only when it was verified.
     */
    internal suspend fun returning(
        ref: SecretRef,
        consent: Boolean,
    ): Authorization? {
        val slot = slot(ref)
        val record = slot.state.withLock { (slot.latest() as? View.Present)?.record }
        return record?.takeIf { it !is SessionRecord.SigningOut }?.let {
            val registration = it.registration
            val idToken = (it as? SessionRecord.SignedIn)?.let { signedIn -> signedIn.tokens.idToken }
            val email = if (registration.emailVerified) registration.email else null
            Authorization.Returning(registration.clientId, idToken, email, consent)
        }
    }

    /**
     * Saves a verified sign-in [record] under [ref] ([Commits]), in [work], unless the caller of
     * [claim] is cancelled before the first write; by default, the claim of a job nobody cancels.
     */
    internal suspend fun commit(
        ref: SecretRef,
        record: SessionRecord.SignedIn,
        returning: Boolean,
        claim: CommitClaim = CommitClaim(Job()),
    ): Commit {
        val slot = slot(ref)
        return work.async { slot.operations.withLock { commits.committed(slot, record, returning, claim) } }.await()
    }
}
