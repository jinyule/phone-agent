package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * Sign-out and deletion of one slot; callers hold
 * [SessionSlot.operations]. Sign-out stops handing out first ([SessionSlot.closing]), waits for a
 * running renewal so the latest refresh token is known, saves [SessionRecord.SigningOut], revokes
 * only a refresh token that is certainly the latest ([Revoker]), then saves the result.
 */
internal class SignOuts(
    private val vault: ChatGptVault,
    private val revoker: Revoker,
) {
    suspend fun signedOut(slot: SessionSlot): SignOutResult {
        slot.closing = true
        slot.state.withLock { slot.renewal }?.join()
        val record = (slot.state.withLock { slot.latest() } as? View.Present)?.record
        return when (record) {
            null, is SessionRecord.SignedOut -> {
                settled(slot, record)
            }

            is SessionRecord.SignedIn -> {
                finished(slot, SessionRecord.SigningOut(record.registration, record.tokens.refreshToken))
            }

            is SessionRecord.SigningOut -> {
                finished(slot, record)
            }

            is SessionRecord.Refreshing, is SessionRecord.NeedsSignIn -> {
                // No refresh token is certainly the latest: sign out here only, unconfirmed.
                finished(slot, SessionRecord.SigningOut(record.registration, revocable = null))
            }
        }
    }

    /** A record not there to sign out ([record] `null`: missing or unreadable) or already signed out. */
    private fun settled(
        slot: SessionSlot,
        record: SessionRecord.SignedOut?,
    ): SignOutResult {
        if (record == null) slot.closing = false
        return when {
            record == null -> SignOutResult.NOT_SIGNED_OUT
            record.revoked -> SignOutResult.CONFIRMED
            else -> SignOutResult.UNCONFIRMED
        }
    }

    private suspend fun finished(
        slot: SessionSlot,
        signingOut: SessionRecord.SigningOut,
    ): SignOutResult {
        val begun = slot.state.withLock { slot.written(signingOut) }
        if (!begun) slot.closing = false
        val revoked =
            begun && signingOut.revocable?.let { revoker.revoked(signingOut.registration.clientId, it) } == true
        val done = SessionRecord.SignedOut(signingOut.registration, revoked)
        val saved = begun && slot.state.withLock { slot.written(done) }
        return when {
            !begun -> SignOutResult.NOT_SIGNED_OUT
            !saved -> SignOutResult.INCOMPLETE
            revoked -> SignOutResult.CONFIRMED
            else -> SignOutResult.UNCONFIRMED
        }
    }

    /** Signs out, then deletes the record; one missing or lost is deleted at once (nothing can be revoked). */
    suspend fun deleted(slot: SessionSlot): Deletion {
        val failure = (slot.state.withLock { slot.latest() } as? View.Failed)?.failure
        val gone = failure == Failure.Fixed.MISSING || failure == Failure.Fixed.LOST
        val signOut = if (gone) SignOutResult.UNCONFIRMED else signedOut(slot)
        val removable = signOut == SignOutResult.CONFIRMED || signOut == SignOutResult.UNCONFIRMED
        return Deletion(signOut, removable && slot.state.withLock { removed(slot) })
    }

    private suspend fun removed(slot: SessionSlot): Boolean =
        try {
            vault.delete(slot.ref)
            slot.cached = null
            slot.closing = false
            true
        } catch (ignoredKept: IOException) {
            // The record stays as it was (signed out); deleting again may work.
            false
        }
}
