package dev.phoneagent.app.setup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the pairing notification shows (design §3.1): [PairingNotifier] in the app, a fake in tests. */
internal interface PairingNotices {
    /**
     * Asks for the code, with an inline reply; says first why the last try did not pair
     * ([problem]), or that what was typed is no code ([invalid]), when so. An ask for [invalid]
     * answers a reply: once the reply was taken back ([withdraw], [paired]) and no ask came since,
     * that reply was to an ask that is over, and nothing is posted.
     */
    fun ask(
        problem: PairingProblem?,
        invalid: Boolean,
    )

    /** A code is being paired with: no reply now. */
    fun pairing()

    /** It paired; the helper is started. Goes away by itself. */
    fun paired()

    /** No notification any more. */
    fun withdraw()

    /**
     * A reply was sent from the notification. The system shows it there, with a spinner, until
     * the notification is posted again: the next notice is posted even when it shows the same.
     */
    fun replied()

    /** Whether the notification can show: this app's notifications are on, and its channel is not off. */
    fun available(): Boolean

    /**
     * Asks for the code, saying [problem] first, unless a pairing notification is up: one asked
     * for while it could not show never was.
     */
    fun askAgain(problem: PairingProblem?)
}

/** What the setup screens ask of the pairing ([PairingFlow] in the app); each returns at once. */
internal interface PairingActions {
    /** The user goes to pair. */
    fun start()

    /** The user goes to pair while the notification cannot show (design §3.3). */
    fun withoutNotifications()

    /** The user is back at the setup. */
    fun touch()

    /** The user typed [code], and the [port] of the dialog or `null`, in the app. */
    fun submit(
        code: PairingDigits,
        port: Int?,
    )
}

/**
 * The pairing the user does through the setup (design §3): the "pair" button ([start]), a code
 * replied to the notification ([reply]) and a code typed in the app ([submit]), on [pairing], with
 * the notification ([notices]) following. Every call returns at once; the work runs on [scope].
 */
internal class PairingFlow(
    private val pairing: Pairing,
    private val notices: PairingNotices,
    private val scope: CoroutineScope,
    private val replyBudgetMs: Long,
) : PairingActions {
    /**
     * The user goes to pair: the search for the dialog starts and, while it runs, the notification
     * asks for the code ([Pairing.start]; under the search's lock, as its end takes the notification
     * back under it).
     */
    override fun start() {
        scope.launch { pairing.start { notices.ask(problem = null, invalid = false) } }
    }

    /**
     * The user went to pair while the notification could not show: nothing is searched for, the
     * page asks to turn it on first ([PairingState.withoutNotifications]).
     */
    override fun withoutNotifications() {
        scope.launch { pairing.withoutNotifications() }
    }

    /**
     * The user is back at the pairing step: the search under way goes on longer. Once the
     * notification can show, the page goes to pair as usual again; while a search runs, the
     * notification asks for the code unless it is up already ([Pairing.askIfSearching]).
     */
    override fun touch() {
        scope.launch {
            pairing.touch()
            if (notices.available()) {
                pairing.notificationsBack()
                pairing.askIfSearching(notices::askAgain)
            }
        }
    }

    /**
     * [typed] replied to the notification, which is posted again whatever follows, as the system
     * shows a reply in it until it is ([PairingNotices.replied]). What is no code is asked for
     * again at once, unless that reply was taken back since ([PairingNotices.ask]). A code is sent
     * now, as this is called: once its submit's turn comes ([Pairing.submit]) it replaces the
     * notification, then says it paired or, while a search runs, asks again with why not
     * ([replyNotices]; under the locks its submit holds, so a start or the next submit comes after
     * it). A code another one paired before is not tried, and posts nothing more: that pairing's
     * notices are up. [done] is called once that is over, or after [replyBudgetMs] at most (a
     * receiver's time is short): the pairing goes on.
     */
    fun reply(
        typed: CharSequence,
        done: () -> Unit,
    ) {
        val after = pairing.pairings
        val code = PairingInput.code(typed)
        val replied =
            scope.launch {
                notices.replied()
                if (code == null) {
                    notices.ask(problem = null, invalid = true)
                } else {
                    pairing.submit(code, port = null, after, replyNotices)
                }
            }
        scope.launch {
            try {
                withTimeoutOrNull(replyBudgetMs) { replied.join() }
            } finally {
                done()
            }
        }
    }

    /**
     * How a code replied to the notification shows there as its submit goes ([SubmitListener]):
     * pairing, paired, or asked for again with why not.
     */
    private val replyNotices =
        object : SubmitListener {
            override fun accepted() = notices.pairing()

            override fun paired() = notices.paired()

            override fun failed(problem: PairingProblem?) = notices.ask(problem, invalid = false)
        }

    /**
     * [code] typed in the app, with the [port] the user typed or `null`; sent now, as this is
     * called ([Pairing.submit]). How it ended shows in [Pairing.state]; the notification goes when
     * it paired, with the search.
     */
    override fun submit(
        code: PairingDigits,
        port: Int?,
    ) {
        val after = pairing.pairings
        scope.launch { pairing.submit(code, port, after) }
    }
}
