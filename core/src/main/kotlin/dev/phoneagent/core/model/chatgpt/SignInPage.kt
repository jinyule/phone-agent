package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Opens the authorization URL in the user's browser. */
public fun interface BrowserOpener {
    /**
     * Opens [url]; `false` when no browser could take it. The URL carries the attempt's secrets
     * and possibly an ID token: it is never logged or kept. It takes from the attempt's time: when
     * that is up first, it is cancelled and the attempt has [SignInResult.TIMED_OUT].
     */
    public suspend fun open(url: String): Boolean
}

/** What one sign-in attempt came to. Every result but the two signed-in ones changed no record. */
public enum class SignInResult {
    /** Signed in, with plan use: requests can go out. */
    SIGNED_IN,

    /** Signed in without plan use: the sign-in holds, no request goes out until it is turned on. */
    PLAN_DISABLED,

    /** The user, or the server, refused the authorization. */
    DENIED,

    /** The browser did not open, or no callback came, before the attempt's time ran out. */
    TIMED_OUT,

    /** No browser took the authorization URL. */
    NO_BROWSER,

    /** No loopback port could be listened on. */
    NO_LOOPBACK,

    /** This install's host id cannot be read or saved now. */
    HOST_ID_UNAVAILABLE,

    /** The server refused the authorization code (used, expired or not this attempt's). */
    CODE_REJECTED,

    /** The code exchange did not go out. */
    NETWORK,

    /** The exchange gave no usable answer, or its ID token did not check out. */
    FAILED,

    /** Signing in again reached another account than the registration's. */
    OTHER_ACCOUNT,

    /** The registration changed meanwhile (taken, gone, unreadable, lost or signing out). */
    NOT_NOW,

    /** The sign-in could not be saved. */
    SAVE_FAILED,

    ;

    /** Whether the attempt signed in. */
    public val signedIn: Boolean get() = this == SIGNED_IN || this == PLAN_DISABLED
}

/**
 * What [SignInPage.signIn] came to.
 *
 * @property result what the attempt came to.
 * @property unfinishedConnection a client was issued for a new registration that did not
 *   complete, so the user's ChatGPT settings may now list an unfinished PhoneAgent connection they
 *   can remove there.
 * @property retriesLeft how many more attempts on this page reuse that client; at 0 it is dropped.
 */
public class SignInOutcome internal constructor(
    public val result: SignInResult,
    public val unfinishedConnection: Boolean,
    public val retriesLeft: Int,
) {
    override fun toString(): String =
        "SignInOutcome($result, unfinishedConnection=$unfinishedConnection, retriesLeft=$retriesLeft)"
}

/**
 * One sign-in page for [ref]: a new registration, or signing in again to the one under [ref]. One
 * attempt at a time. A client issued for a new registration that did not complete is kept only
 * here, in memory, for [MAX_RETRIES] more attempts (each with fresh state, nonce and verifier);
 * then it is dropped. Leaving the page drops it too.
 */
public class SignInPage internal constructor(
    private val attempts: SignInAttempts,
    private val ref: SecretRef,
    private val returning: Boolean,
) {
    private val lock = Mutex()
    private var unfinished: ClientId? = null
    private var retriesLeft = 0

    /**
     * Runs one attempt: opens the authorization in [browser], answers the callback with [page], and
     * on a code saves the sign-in. [consent] asks for the consent screen again, for turning plan use
     * on; only signing in again uses it. Cancelling the caller ends the wait, and counts from the
     * cancel itself: an exchange already under way finishes, and its tokens are revoked rather than
     * saved unless their first write had begun by then.
     */
    public suspend fun signIn(
        browser: BrowserOpener,
        page: CallbackPage,
        consent: Boolean = false,
    ): SignInOutcome =
        lock.withLock {
            val held = unfinished
            val mode =
                when {
                    returning -> SignInMode.Again(consent)
                    held == null -> SignInMode.New
                    else -> SignInMode.Retry(held)
                }
            val attempted = attempts.attempt(ref, mode, browser, page)
            val result = attempted.result
            val client = held ?: attempted.unfinished.takeUnless { returning }
            retriesLeft =
                when {
                    result.signedIn || client == null -> 0
                    held == null -> MAX_RETRIES
                    else -> retriesLeft - 1
                }
            unfinished = if (retriesLeft > 0) client else null
            SignInOutcome(result, unfinishedConnection = client != null && !result.signedIn, retriesLeft)
        }
}

/** Attempts after the first that reuse a client issued for a new registration. */
private const val MAX_RETRIES = 3
