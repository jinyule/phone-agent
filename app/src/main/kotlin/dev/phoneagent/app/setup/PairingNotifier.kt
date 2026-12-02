package dev.phoneagent.app.setup

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R

/**
 * The pairing notification (design §3.1), on its own channel [CHANNEL] at high importance, so it
 * can show over the system settings where the user reads the code. While it asks, it has an inline
 * reply under [KEY] whose PendingIntent is mutable, as RemoteInput needs, and explicit, to the
 * receiver that is not exported ([PairingReplyReceiver]); a tap on it opens the setup with an
 * immutable one. It never carries a reply history ([NotificationCompat.Builder.setRemoteInputHistory]
 * is not called), so no code is left in its extras. Only a change is posted (the system sheds
 * more than a few posts a second), or any notice after a reply; nothing while notifications are
 * off. [askAgain] asks only while no pairing notification is up, as the system has it.
 *
 * Each notice goes by itself, also once the process is gone: an ask when the search ends, as
 * [extendTo] last told it ([now]'s clock; [SetupConfig.pairingSearchMs] before it told), the
 * notice that it pairs after [SetupConfig.pairingNoticeMs], the one that it paired after
 * [SetupConfig.pairedNoticeMs]. Once the search ended ([withdraw]) or it paired ([paired]), the
 * reply's PendingIntent is cancelled: no one can send it any more, and the next ask makes a new
 * one. A reply that was sent before and arrives after that is to an ask that is over: an ask for
 * [PairingNotices.ask]'s invalid then posts nothing, until an ask is posted again. A process made
 * again while one asks leaves its reply as it is, and does not know whether it was taken back:
 * there such an ask is posted. Thread-safe.
 */
internal class PairingNotifier(
    private val app: Context,
    private val config: SetupConfig,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : PairingNotices {
    private val manager = NotificationManagerCompat.from(app)

    /** Guarded by this: what was posted last, or `null` when nothing is up. */
    private var shown: Shown? = null

    /** Guarded by this: where the search ends, on [now]'s clock; 0 before [extendTo] told. */
    private var until = 0L

    /** Guarded by this: the reply was taken back ([withdraw], [paired]), and no ask was posted since. */
    private var takenBack = false

    /**
     * Guarded by this: a reply was sent from the notification ([replied]), which the system shows
     * in it until it is posted again; the next post posts even what is up.
     */
    private var replyShown = false

    /** One notification as posted; equal ones are not posted again. */
    private sealed interface Shown {
        data class Ask(
            val problem: PairingProblem?,
            val invalid: Boolean,
        ) : Shown

        data object Pairing : Shown

        data object Paired : Shown
    }

    @Synchronized
    override fun ask(
        problem: PairingProblem?,
        invalid: Boolean,
    ) {
        if (invalid && takenBack) return
        post(Shown.Ask(problem, invalid))
    }

    override fun pairing() = post(Shown.Pairing)

    @Synchronized
    override fun paired() {
        post(Shown.Paired)
        takeBackReply(app)
        takenBack = true
    }

    @Synchronized
    override fun withdraw() {
        manager.cancel(NotificationIds.PAIRING)
        shown = null
        takeBackReply(app)
        takenBack = true
    }

    @Synchronized
    override fun replied() {
        replyShown = true
    }

    override fun available(): Boolean = pairingNotificationShows(manager)

    /**
     * The search goes on until [until], on [now]'s clock: an ask that is up is posted again to go
     * when it does, without alerting again. An end before one told already changes nothing.
     */
    @Synchronized
    fun extendTo(until: Long) {
        if (until <= this.until) return
        this.until = until
        (shown as? Shown.Ask)?.let(::show)
    }

    @Synchronized
    override fun askAgain(problem: PairingProblem?) {
        if (manager.activeNotifications.any { it.id == NotificationIds.PAIRING }) return
        shown = null
        post(Shown.Ask(problem, invalid = false))
    }

    @Synchronized
    private fun post(next: Shown) {
        if (replyShown || next != shown) show(next)
    }

    /** Posts [next], also when it is up already. */
    @Synchronized
    private fun show(next: Shown) {
        manager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(app.getString(R.string.pairing_channel))
                .setDescription(app.getString(R.string.pairing_channel_description))
                .build(),
        )
        if (!manager.areNotificationsEnabled()) return
        @Suppress("MissingPermission") // Checked just above; without it the user pairs in the app.
        manager.notify(NotificationIds.PAIRING, notification(next))
        shown = next
        replyShown = false
        if (next is Shown.Ask) takenBack = false
    }

    private fun notification(shown: Shown): Notification {
        val builder =
            NotificationCompat
                .Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_task_notification)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setContentIntent(openSetup(app))
                .setOnlyAlertOnce(true)
        return when (shown) {
            is Shown.Ask -> {
                val reason = reasonText(shown.invalid, shown.problem)?.let(app::getString)
                val text = listOfNotNull(reason, app.getString(R.string.pairing_ask_text))
                builder
                    .setContentTitle(app.getString(R.string.pairing_ask_title))
                    .setContentText(text.first())
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text.joinToString("\n")))
                    .setOngoing(true)
                    .setTimeoutAfter((until - now()).takeIf { it > 0 } ?: config.pairingSearchMs)
                    .addAction(reply(app))
                    .build()
            }

            Shown.Pairing -> {
                builder
                    .setContentTitle(app.getString(R.string.pairing_in_progress))
                    .setOngoing(true)
                    .setTimeoutAfter(config.pairingNoticeMs)
                    .build()
            }

            Shown.Paired -> {
                builder
                    .setContentTitle(app.getString(R.string.pairing_paired))
                    .setAutoCancel(true)
                    .setTimeoutAfter(config.pairedNoticeMs)
                    .build()
            }
        }
    }

    internal companion object {
        /** The pairing channel's id. */
        const val CHANNEL: String = "pairing"

        /** The RemoteInput key of the code, for the receiver ([PairingReplyReceiver]). */
        const val KEY: String = "pairing_code"
    }
}

private const val REQUEST_REPLY = 0
private const val REQUEST_OPEN = 1

/** That what was typed is no code ([invalid]), else why the last try did not pair; `null` for neither. */
@StringRes
private fun reasonText(
    invalid: Boolean,
    problem: PairingProblem?,
): Int? = if (invalid) R.string.setup_issue_pairing_code_invalid else problem?.let(::pairingProblemText)

/** The inline reply: explicit, to the receiver of this app only, mutable for the reply's text. */
private fun reply(app: Context): NotificationCompat.Action {
    val flags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val pending = PendingIntent.getBroadcast(app, REQUEST_REPLY, replyIntent(app), flags)
    val input = RemoteInput.Builder(PairingNotifier.KEY).setLabel(app.getString(R.string.pairing_reply_hint)).build()
    return NotificationCompat.Action
        .Builder(0, app.getString(R.string.pairing_reply), pending)
        .addRemoteInput(input)
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
        .setAllowGeneratedReplies(false)
        .setShowsUserInterface(false)
        .setAuthenticationRequired(true)
        .build()
}

/** Cancels the reply's PendingIntent, the one a notice of this or an earlier process holds, when there is one. */
private fun takeBackReply(app: Context) {
    val flags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE
    PendingIntent.getBroadcast(app, REQUEST_REPLY, replyIntent(app), flags)?.cancel()
}

private fun replyIntent(app: Context): Intent = Intent(app, PairingReplyReceiver::class.java)

/** The setup page of the app; immutable, as nothing is filled in. */
private fun openSetup(app: Context): PendingIntent {
    val intent =
        Intent(app, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_SETUP, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    return PendingIntent.getActivity(app, REQUEST_OPEN, intent, flags)
}

/**
 * Whether the pairing notification can show (design §3.3): this app's notifications are on, and its
 * channel ([PairingNotifier.CHANNEL]) is not turned off; one not made yet is not off.
 */
internal fun pairingNotificationShows(manager: NotificationManagerCompat): Boolean {
    val importance = manager.getNotificationChannelCompat(PairingNotifier.CHANNEL)?.importance
    return manager.areNotificationsEnabled() && importance != NotificationManagerCompat.IMPORTANCE_NONE
}

/** What the user reads for [problem], in the notification and on the pairing step (design §8.1). */
@StringRes
internal fun pairingProblemText(problem: PairingProblem): Int =
    when (problem) {
        PairingProblem.NO_SERVICE -> R.string.setup_issue_pairing_no_service
        PairingProblem.UNREACHABLE -> R.string.setup_issue_pairing_unreachable
        PairingProblem.REJECTED -> R.string.setup_issue_pairing_rejected
        PairingProblem.WRONG_CODE -> R.string.setup_issue_pairing_wrong_code
        PairingProblem.TIMEOUT -> R.string.setup_issue_pairing_timeout
        PairingProblem.ERROR -> R.string.setup_issue_pairing_error
        PairingProblem.KEY_STORE_FAILED -> R.string.setup_issue_pairing_key_store_failed
    }
