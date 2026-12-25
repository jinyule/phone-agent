package dev.phoneagent.app.model.chatgpt

import android.util.Log
import dev.phoneagent.app.browser.OpenResult
import dev.phoneagent.app.service.FrontState
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.BrowserOpener
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.SignInOutcome
import dev.phoneagent.core.model.chatgpt.SignInPage
import dev.phoneagent.core.model.chatgpt.SignInResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The process's one ChatGPT sign-in attempt at a time, which outlives the screen that started it:
 * the user is in the browser meanwhile, where the system may end this app's activity.
 *
 * An attempt first takes the phone from every task ([hold]); while a task has it, there is no
 * attempt ([SignInEnd.BUSY]). The hold is given back however the attempt ends (a result, a cancel,
 * a failure nobody expected), but once the browser opened only after this app is in front again: the
 * page may still show the account. [state] tells an attempt's end after the hold is given back, so
 * the user can try again at once.
 *
 * On [scope]'s thread, the main thread, which is [hold]'s. [opener] opens an address in the browser,
 * on whatever thread it needs, and calls back as soon as it did.
 */
@Suppress("LongParameterList") // Its parts of the app, all named where it is built (AppSignIns).
internal class SignInRuns(
    private val scope: CoroutineScope,
    private val signIns: ChatGptSignIns,
    private val hold: () -> AutoCloseable?,
    private val opener: PageOpener,
    private val front: StateFlow<FrontState>,
    private val callback: () -> CallbackText,
    private val leaving: Duration = 2.seconds,
) {
    private val current = MutableStateFlow<SignInRun>(SignInRun.None)
    private var running: Job? = null
    private var page: Page? = null

    /** What the attempt is doing, or what the last one came to until [leave] or the next. */
    val state: StateFlow<SignInRun> = current.asStateFlow()

    /**
     * Starts an attempt: signing in again to [again], or a new sign-in when `null`; with [consent],
     * signing in again asks for plan use again. Nothing while one is under way.
     *
     * A client issued to a new sign-in that did not complete is used again by the next attempts of
     * one, a few times, until [leave].
     */
    fun start(
        again: SecretRef? = null,
        consent: Boolean = false,
    ) {
        if (running != null) return
        val held = hold()
        if (held == null) {
            current.value = SignInRun.Ended(SignInEnd.BUSY)
            return
        }
        // Undispatched, so that the hold is in the attempt's hands before anything can cancel it.
        val attempt = scope.launch(start = CoroutineStart.UNDISPATCHED) { attempt(held, again, consent) }
        running = attempt.takeIf { it.isActive }
    }

    /** Ends the attempt under way: a sign-in whose saving had begun by then still completes. */
    fun cancel() {
        running?.cancel()
    }

    /** The user left the sign-ins: the attempt under way ends, and nothing of it is kept or shown. */
    fun leave() {
        cancel()
        page = null
        if (running == null) current.value = SignInRun.None
    }

    private suspend fun attempt(
        held: AutoCloseable,
        again: SecretRef?,
        consent: Boolean,
    ) {
        current.value = SignInRun.Working
        val browser = Browser()
        var end: SignInRun = SignInRun.Ended(SignInEnd.FAILED)
        try {
            end = signedIn(browser, again, consent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            // Whatever it is, the user can only try again; named by class, as a message may quote the address.
            Log.w(TAG, "sign-in failed (${failure.javaClass.name})")
        } finally {
            try {
                withContext(NonCancellable) { browser.left() }
            } finally {
                held.close()
                running = null
                // Cancelled, nothing is told, also when it had come to something by then.
                current.value = if (currentCoroutineContext().isActive) end else SignInRun.None
            }
        }
    }

    private suspend fun signedIn(
        browser: Browser,
        again: SecretRef?,
        consent: Boolean,
    ): SignInRun {
        val chatGpt = signIns.chatGpt()
        val at =
            page?.takeIf { it.again == again }
                ?: again?.let { Page(it, it, chatGpt.signInAgain(it)) }
                ?: SecretRef(REF_PREFIX + UUID.randomUUID()).let { Page(null, it, chatGpt.newRegistration(it)) }
        page = at
        val text = callback()
        signIns.signingIn(at.ref)
        val outcome =
            try {
                at.page.signIn(browser, CallbackPage(text.title, text.message), consent)
            } finally {
                signIns.signingIn(at.ref)
            }
        if (outcome.result.signedIn) page = null
        return SignInRun.Ended(endOf(outcome, browser.refused), at.ref, outcome.unfinishedConnection)
    }

    /** Opens one attempt's address, and tells when the user is back from it. */
    private inner class Browser : BrowserOpener {
        /** Why the browser did not open, when it did not. */
        var refused: SignInEnd? = null
            private set

        /** How often the app had been left before the browser opened; `null` until it opened. */
        @Volatile
        private var leftBefore: Long? = null

        override suspend fun open(url: String): Boolean {
            val before = front.value.pauses
            // Noted as it opened, not once this returns: a timeout may drop what this returns.
            refused = refusal(opener.open(url) { leftBefore = before })
            return refused == null
        }

        /**
         * Returns once this app is in front after the browser opened, at once when it did not open.
         * The app is still in front for a moment as the browser comes up; one that never leaves the
         * front (side by side with the browser) counts as in front after [leaving].
         */
        suspend fun left() {
            val before = leftBefore ?: return
            withTimeoutOrNull(leaving) { front.first { it.pauses > before } }
            front.first { it.inFront }
        }
    }

    /** A sign-in page: for signing in [again] to a sign-in, or for a new one under [ref]. */
    private class Page(
        val again: SecretRef?,
        val ref: SecretRef,
        val page: SignInPage,
    )
}

/** Opens a page in the user's browser for [SignInRuns]. */
internal fun interface PageOpener {
    /** Opens [url], calling [opened] at the moment the browser was started. Never logs [url]. */
    suspend fun open(
        url: String,
        opened: () -> Unit,
    ): OpenResult
}

/** The page the browser shows once the sign-in came back to this app. */
internal data class CallbackText(
    val title: String,
    val message: String,
)

/** What [SignInRuns] is doing. */
internal sealed interface SignInRun {
    /** Nothing, and nothing to tell. */
    data object None : SignInRun

    /** An attempt is under way: opening the browser, waiting for the user there, or finishing. */
    data object Working : SignInRun

    /**
     * The last attempt came to [end].
     *
     * @property ref the sign-in it was for, `null` when there was no attempt ([SignInEnd.BUSY]) or it failed early.
     * @property unfinishedConnection whether ChatGPT's settings may now list an unfinished connection
     *   of this app, which the user can remove there.
     */
    data class Ended(
        val end: SignInEnd,
        val ref: SecretRef? = null,
        val unfinishedConnection: Boolean = false,
    ) : SignInRun
}

/** What a sign-in attempt came to. */
internal enum class SignInEnd {
    /** Signed in, with plan use. */
    SIGNED_IN,

    /** Signed in without plan use: no request goes out until the user allows it. */
    PLAN_DISABLED,

    /** A task is under way, or was not over yet, so the browser was not opened. */
    BUSY,

    /** The user, or ChatGPT, refused. */
    DENIED,

    /** The user did not finish in time. */
    TIMED_OUT,

    /** There is no browser. */
    NO_BROWSER,

    /** There are browsers, but no default one. */
    NO_DEFAULT_BROWSER,

    /** The browser could not be started. */
    BROWSER_FAILED,

    /** The phone could not take the browser's answer, or keep what identifies this install. */
    PHONE,

    /** ChatGPT could not be reached. */
    NETWORK,

    /** ChatGPT's answer could not be used. */
    FAILED,

    /** Signing in again reached another account than the sign-in's. */
    OTHER_ACCOUNT,

    /** The sign-in cannot be signed in to now: it is being signed out, gone, or cannot be read. */
    NOT_NOW,

    /** Signed in, but the sign-in could not be saved. */
    SAVE_FAILED,
}

private fun refusal(result: OpenResult): SignInEnd? =
    when (result) {
        OpenResult.OPENED -> null
        OpenResult.NO_BROWSER -> SignInEnd.NO_BROWSER
        OpenResult.NO_DEFAULT_BROWSER -> SignInEnd.NO_DEFAULT_BROWSER
        OpenResult.LAUNCH_FAILED -> SignInEnd.BROWSER_FAILED
    }

/** What [outcome] tells the user; [refused] says more than "no browser" when the browser did not open. */
private fun endOf(
    outcome: SignInOutcome,
    refused: SignInEnd?,
): SignInEnd =
    when (outcome.result) {
        SignInResult.SIGNED_IN -> SignInEnd.SIGNED_IN
        SignInResult.PLAN_DISABLED -> SignInEnd.PLAN_DISABLED
        SignInResult.DENIED -> SignInEnd.DENIED
        SignInResult.TIMED_OUT -> SignInEnd.TIMED_OUT
        SignInResult.NO_BROWSER -> refused ?: SignInEnd.NO_BROWSER
        SignInResult.NO_LOOPBACK, SignInResult.HOST_ID_UNAVAILABLE -> SignInEnd.PHONE
        SignInResult.NETWORK -> SignInEnd.NETWORK
        SignInResult.CODE_REJECTED, SignInResult.FAILED -> SignInEnd.FAILED
        SignInResult.OTHER_ACCOUNT -> SignInEnd.OTHER_ACCOUNT
        SignInResult.NOT_NOW -> SignInEnd.NOT_NOW
        SignInResult.SAVE_FAILED -> SignInEnd.SAVE_FAILED
    }

private const val TAG = "PhoneAgentSignIn"
private const val REF_PREFIX = "chatgpt/"
