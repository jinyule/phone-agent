package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.withLock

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
}

/**
 * Commits a verified sign-in into a slot, and saves that the plan notice was shown; callers hold
 * [SessionSlot.operations]. A new registration needs the ref free; signing in again needs a readable
 * record of the same account that is not signing out, and keeps its creation time and plan notice.
 * Both wait for a running renewal, so a late renewal never overwrites them. A commit ends a
 * sign-out's stop on handing out.
 */
internal class Commits(
    private val limits: SessionLimits,
) {
    suspend fun committed(
        slot: SessionSlot,
        record: SessionRecord.SignedIn,
        returning: Boolean,
    ): Commit = afterRenewal(slot) { written(slot, record, returning) }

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
    ): Commit {
        val view = slot.latest()
        val current = (view as? View.Present)?.record
        val refused =
            when {
                !returning -> Commit.NOT_NOW.takeIf { (view as? View.Failed)?.failure != Failure.Fixed.MISSING }
                current == null || current is SessionRecord.SigningOut -> Commit.NOT_NOW
                !current.registration.sameAccount(record.registration) -> Commit.OTHER_ACCOUNT
                else -> null
            }
        val kept =
            current?.let {
                SessionRecord.SignedIn(record.registration.keeping(it.registration), record.tokens)
            }
        // On failure nothing is remembered: the new tokens are dropped, the record stays as it was.
        val saved = refused == null && slot.written(kept ?: record, limits.saveAttempts)
        if (saved) slot.closing = false
        return refused ?: if (saved) Commit.DONE else Commit.SAVE_FAILED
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
