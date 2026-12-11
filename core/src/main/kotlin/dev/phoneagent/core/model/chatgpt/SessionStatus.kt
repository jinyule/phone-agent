package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError

/** Where a sign-in stands, for the settings screen ([ChatGptSessions.status]). */
public enum class SessionState {
    /** Signed in with plan use: requests may go out. */
    SIGNED_IN,

    /** Signed in without plan use: no request goes out until plan use is turned on. */
    PLAN_DISABLED,

    /** Signing in again with the same client is needed ([SessionStatus.signInReason]). */
    NEEDS_SIGN_IN,

    /** A sign-out began and did not finish; no token goes out, and signing out again finishes it. */
    SIGNING_OUT,

    /** Signed out; the registration is kept for signing in again. */
    SIGNED_OUT,

    /** There is no record under the ref. */
    MISSING,

    /** The record cannot be read now; it stays, and is read again next time. */
    UNREADABLE,

    /**
     * The record can never be read again; signing in makes a new connection, the old one stays in
     * ChatGPT's settings.
     */
    LOST,
}

/**
 * A sign-in's state, with what the settings screen shows of it.
 *
 * @property state where the sign-in stands.
 * @property signInReason why signing in again is needed, for [SessionState.NEEDS_SIGN_IN] only.
 * @property email the account's email, when the record holds one.
 * @property createdAtMs when the registration first signed in (Unix milliseconds), when there is a record.
 * @property planNoticeShown whether the first-use notice of plan use was shown for this registration
 *   ([ChatGptSessions.markPlanNoticeShown]).
 */
public class SessionStatus internal constructor(
    public val state: SessionState,
    public val signInReason: SignInReason?,
    public val email: String?,
    public val createdAtMs: Long?,
    public val planNoticeShown: Boolean,
) {
    override fun toString(): String = "SessionStatus($state, $signInReason)"
}

/** What a sign-out came to ([ChatGptSessions.signOut]). */
public enum class SignOutResult {
    /** Signed out, and the server confirmed the revocation. */
    CONFIRMED,

    /** Signed out here; the server did not confirm the revocation, or nothing could be revoked. */
    UNCONFIRMED,

    /** Not signed out: the record could not be read or written. Nothing changed; tokens still go out. */
    NOT_SIGNED_OUT,

    /**
     * Stopped part way: no token goes out, but the local sign-out was not saved. Signing out
     * again finishes it.
     */
    INCOMPLETE,
}

/**
 * What deleting a registration came to ([ChatGptSessions.delete]).
 *
 * @property signOut the sign-out before the deletion.
 * @property deleted whether the record is gone.
 */
public class Deletion internal constructor(
    public val signOut: SignOutResult,
    public val deleted: Boolean,
) {
    override fun toString(): String = "Deletion($signOut, deleted=$deleted)"
}

/**
 * Why [ChatGptSessions] handed out no token; [error] is what the caller sees, with fixed text only.
 * `waitMs` is what is left of the pause that keeps the token back ([Pause]), when one does: a
 * failure a retry may get past names it as its error's wait, and the others leave it out.
 */
internal sealed interface Failure {
    fun error(waitMs: Long? = null): ModelError

    /** Failures that carry nothing. */
    enum class Fixed : Failure {
        /** No record under the ref. */
        MISSING,

        /** The record cannot be read now ([VaultUnavailable], or any other read failure). */
        UNREADABLE,

        /** The record can never be read ([VaultLost], or bytes that are not a record). */
        LOST,

        /** A record could not be saved, so nothing was handed out. */
        STORAGE,

        /** The token endpoint refused the client (`invalid_client`); the tokens are kept. */
        CLIENT,

        /** The grant does not include plan use. */
        PLAN,

        /** The sign-in ended: expired, set aside after an unknown refresh, or signing out. */
        ENDED,

        /** The refresh went nowhere ([TokenReply.NotSent]); the tokens are kept. */
        NOT_SENT,

        /**
         * The renewed token was no longer usable once saved (expired, or the clock is before its
         * issue); the new tokens are kept, and the next hand-out renews them.
         */
        LATE,
        ;

        override fun error(waitMs: Long?): ModelError =
            when (this) {
                MISSING -> ModelError.Auth("ChatGPT sign-in not found; sign in again")
                UNREADABLE -> ModelError.Auth("ChatGPT sign-in cannot be read right now; try again later")
                LOST -> ModelError.Auth("ChatGPT sign-in can no longer be read; sign in again")
                STORAGE -> ModelError.Auth("ChatGPT sign-in could not be saved; try again")
                CLIENT -> ModelError.Auth("ChatGPT did not accept this app's sign-in client")
                PLAN -> ModelError.PlanNotEligible("this sign-in does not include ChatGPT plan use")
                ENDED -> ModelError.SignInExpired()
                NOT_SENT -> ModelError.Network(NOT_SENT_DETAIL, retryAfterMs = waitMs)
                LATE -> ModelError.Network("ChatGPT sign-in was renewed too late to use; try again")
            }
    }

    /**
     * The token endpoint asked to wait ([retryAfterMs] when it said how long); the tokens are kept.
     * Its error names what is left of the pause it set ([Pause]), not what was asked.
     */
    class RateLimited(
        val retryAfterMs: Long?,
    ) : Failure {
        override fun error(waitMs: Long?): ModelError = ModelError.RateLimited(waitMs)
    }

    /**
     * The token endpoint turned the refresh down with HTTP [status] and a code that ends nothing;
     * the tokens are kept. Its error names no wait: a refusal does not pass in seconds.
     */
    class Refused(
        val status: Int,
    ) : Failure {
        override fun error(waitMs: Long?): ModelError =
            ModelError.Server(status, "ChatGPT refused to renew the sign-in")
    }
}

/** The status [view] shows; a sign-out under way ([closing]) shows over a signed-in record. */
internal fun statusOf(
    view: View,
    closing: Boolean,
): SessionStatus {
    val record = (view as? View.Present)?.record
    val state =
        when (record) {
            null -> failedState((view as View.Failed).failure)
            is SessionRecord.SignedIn -> if (closing) SessionState.SIGNING_OUT else signedInState(record)
            is SessionRecord.Refreshing, is SessionRecord.NeedsSignIn -> SessionState.NEEDS_SIGN_IN
            is SessionRecord.SigningOut -> SessionState.SIGNING_OUT
            is SessionRecord.SignedOut -> SessionState.SIGNED_OUT
        }
    val reason =
        when {
            record is SessionRecord.NeedsSignIn -> record.reason
            state == SessionState.NEEDS_SIGN_IN -> SignInReason.UNCERTAIN
            else -> null
        }
    val registration = record?.registration
    return SessionStatus(
        state,
        reason,
        registration?.email,
        registration?.createdAtMs,
        registration?.planNoticeShown == true,
    )
}

private fun signedInState(record: SessionRecord.SignedIn): SessionState =
    if (record.tokens.plan) SessionState.SIGNED_IN else SessionState.PLAN_DISABLED

/** A failed read: only [Failure.Fixed.MISSING], [Failure.Fixed.LOST] and [Failure.Fixed.UNREADABLE] come from one. */
private fun failedState(failure: Failure.Fixed): SessionState =
    when {
        failure == Failure.Fixed.MISSING -> SessionState.MISSING
        failure == Failure.Fixed.LOST -> SessionState.LOST
        else -> SessionState.UNREADABLE
    }

private const val NOT_SENT_DETAIL = "ChatGPT sign-in could not be renewed: the request did not go out"
