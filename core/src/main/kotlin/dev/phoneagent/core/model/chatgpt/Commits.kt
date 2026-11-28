package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/** What committing a sign-in came to ([ChatGptSessions.commit]). */
internal enum class Commit {
    /** Written; tokens go out from it. */
    DONE,

    /** Signing in again reached another account (issuer, subject or client) than the record's: nothing changed. */
    OTHER_ACCOUNT,

    /** The record changed under the attempt (gone, taken, unreadable or lost, or signing out): nothing changed. */
    NOT_NOW,

    /** The record could not be written: nothing changed. */
    SAVE_FAILED,

    /** The attempt was cancelled before anything was written ([CommitClaim]): nothing changed. */
    CANCELLED,
}

/**
 * Whether a sign-in attempt still wants its commit. The caller's [cancel] and the commit's [begin],
 * just before its first write, race once; the first wins.
 */
internal class CommitClaim {
    private val state = AtomicReference(ClaimState.WANTED)

    /** `true` when the commit may start writing; from then on [cancel] changes nothing. */
    fun begin(): Boolean = state.compareAndSet(ClaimState.WANTED, ClaimState.COMMITTING)

    /** The caller stopped waiting: a commit that has not begun writing writes nothing. */
    fun cancel() {
        state.compareAndSet(ClaimState.WANTED, ClaimState.CANCELLED)
    }
}

private enum class ClaimState { WANTED, COMMITTING, CANCELLED }

/**
 * Commits a verified sign-in into a slot, and saves that the plan notice was shown; callers hold
 * [SessionSlot.operations]. A new registration needs the ref free; signing in again needs a readable
 * record of the same account that is not signing out, and keeps its creation time and plan notice.
 * Both wait for a running renewal, so a late renewal never overwrites them. A commit ends a
 * sign-out's stop on handing out.
 *
 * A commit decides under [SessionSlot.state], once no renewal runs and just before its first
 * write, whether it goes ahead ([CommitClaim.begin]): one cancelled by then writes nothing
 * ([Commit.CANCELLED]). One that began writes up to [SessionLimits.saveAttempts] times, and what it
 * comes to stands even when its caller is gone by then.
 */
internal class Commits(
    private val limits: SessionLimits,
) {
    suspend fun committed(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
        returning: Boolean,
        claim: CommitClaim,
    ): Commit = afterRenewal(slot) { written(slot, record, returning, claim) }

    /** Saves that the plan notice was shown: `true` once on disk, `false` without a readable record or a write. */
    suspend fun noticed(slot: SessionSlot): Boolean =
        afterRenewal(slot) {
            val record = (slot.latest() as? View.Present)?.record
            when {
                record == null -> false
                record.registration.planNoticeShown -> true
                else -> slot.written(record.registered(record.registration.noticed()), limits.saveAttempts)
            }
        }

    /** [action] under [SessionSlot.state] once no renewal runs. */
    private suspend fun <T : Any> afterRenewal(
        slot: SessionSlot,
        action: suspend () -> T,
    ): T {
        var result: T?
        var running: Deferred<Outcome>? = null
        do {
            running?.join()
            result =
                slot.state.withLock {
                    running = slot.renewal
                    if (running == null) action() else null
                }
        } while (result == null)
        return result
    }

    private suspend fun written(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
        returning: Boolean,
        claim: CommitClaim,
    ): Commit {
        val view = slot.latest()
        val current = (view as? View.Present)?.record
        val kept =
            current?.let {
                SessionRecord.SignedIn(record.registration.keeping(it.registration), record.tokens)
            }
        val stopped = refusal(view, record, returning) ?: if (claim.begin()) null else Commit.CANCELLED
        // On failure nothing is remembered: the new tokens are dropped, the record stays as it was.
        val saved = stopped == null && slot.written(kept ?: record, limits.saveAttempts)
        if (saved) slot.closing = false
        return stopped ?: if (saved) Commit.DONE else Commit.SAVE_FAILED
    }
}

/** Why [record] cannot be committed over [view] (the latest record or why there is none), or `null`. */
private fun refusal(
    view: View,
    record: SessionRecord.SignedIn,
    returning: Boolean,
): Commit? {
    val current = (view as? View.Present)?.record
    return when {
        !returning -> Commit.NOT_NOW.takeIf { (view as? View.Failed)?.failure != Failure.Fixed.MISSING }
        current == null || current is SessionRecord.SigningOut -> Commit.NOT_NOW
        !current.registration.sameAccount(record.registration) -> Commit.OTHER_ACCOUNT
        else -> null
    }
}

private fun Registration.sameAccount(other: Registration): Boolean =
    issuer == other.issuer && subject == other.subject && clientId == other.clientId

/** This registration with [old]'s creation time and plan notice: signing in again keeps them. */
private fun Registration.keeping(old: Registration): Registration =
    Registration(issuer, clientId, subject, email, emailVerified, nonce, authTime, old.createdAtMs, old.planNoticeShown)

/** This record with [registration] in place of its own, the rest as it is. */
private fun SessionRecord.registered(registration: Registration): SessionRecord =
    when (this) {
        is SessionRecord.SignedIn -> SessionRecord.SignedIn(registration, tokens)
        is SessionRecord.Refreshing -> SessionRecord.Refreshing(registration, tokens)
        is SessionRecord.NeedsSignIn -> SessionRecord.NeedsSignIn(registration, reason)
        is SessionRecord.SigningOut -> SessionRecord.SigningOut(registration, revocable)
        is SessionRecord.SignedOut -> SessionRecord.SignedOut(registration, revoked)
    }

/** This registration, with its plan notice shown. */
private fun Registration.noticed(): Registration =
    Registration(issuer, clientId, subject, email, emailVerified, nonce, authTime, createdAtMs, planNoticeShown = true)
