package dev.phoneagent.app.setup

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.R

/**
 * The pairing notification (design §3.1), on its own channel [CHANNEL] at high importance, so it
 * can show over the system settings where the user reads the code. While it asks, it has an inline
 * reply under [KEY] whose PendingIntent is mutable, as RemoteInput needs, and explicit, to the
 * receiver that is not exported ([PairingReplyReceiver]); a tap on it opens the setup with an
 * immutable one. It never carries a reply history ([NotificationCompat.Builder.setRemoteInputHistory]
 * is not called), so no code is left in its extras. Only a change is posted (the system sheds
 * more than a few posts a second), or any notice after a reply; nothing while notifications are
 * off. [askAgain] asks only while no pairing notification is up, as the system has it. Thread-safe.
 */
internal class PairingNotifier(
    private val app: Context,
    private val config: SetupConfig,
) : PairingNotices {
    private val manager = NotificationManagerCompat.from(app)

    /** Guarded by this: what was posted last, or `null` when nothing is up. */
    private var shown: Shown? = null

    /** One notification as posted; equal ones are not posted again. */
    private sealed interface Shown {
        data class Ask(
            val problem: PairingProblem?,
            val invalid: Boolean,
        ) : Shown

        data object Pairing : Shown

        data object Paired : Shown
    }

    override fun ask(
        problem: PairingProblem?,
        invalid: Boolean,
    ) = post(Shown.Ask(problem, invalid))

    override fun pairing() = post(Shown.Pairing)

    override fun paired() = post(Shown.Paired)

    @Synchronized
    override fun withdraw() {
        manager.cancel(NOTIFICATION_ID)
        shown = null
    }

    @Synchronized
    override fun replied() {
        shown = null
    }

    override fun available(): Boolean = pairingNotificationShows(manager)

    @Synchronized
    override fun askAgain(problem: PairingProblem?) {
        if (manager.activeNotifications.any { it.id == NOTIFICATION_ID }) return
        shown = null
        post(Shown.Ask(problem, invalid = false))
    }

    @Synchronized
    private fun post(next: Shown) {
        if (next == shown) return
        manager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName(app.getString(R.string.pairing_channel))
                .setDescription(app.getString(R.string.pairing_channel_description))
                .build(),
        )
        if (!manager.areNotificationsEnabled()) return
        @Suppress("MissingPermission") // Checked just above; without it the user pairs in the app.
        manager.notify(NOTIFICATION_ID, notification(next))
        shown = next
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
                val text = listOfNotNull(reason(shown)?.let(app::getString), app.getString(R.string.pairing_ask_text))
                builder
                    .setContentTitle(app.getString(R.string.pairing_ask_title))
                    .setContentText(text.first())
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text.joinToString("\n")))
                    .setOngoing(true)
                    .setTimeoutAfter(config.pairingSearchMs)
                    .addAction(reply())
                    .build()
            }

            Shown.Pairing -> {
                builder.setContentTitle(app.getString(R.string.pairing_in_progress)).setOngoing(true).build()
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

    @StringRes
    private fun reason(ask: Shown.Ask): Int? =
        if (ask.invalid) R.string.setup_issue_pairing_code_invalid else ask.problem?.let(::pairingProblemText)

    /** The inline reply: explicit, to the receiver of this app only, mutable for the reply's text. */
    private fun reply(): NotificationCompat.Action {
        val intent = Intent(app, PairingReplyReceiver::class.java)
        val flags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val pending = PendingIntent.getBroadcast(app, REQUEST_REPLY, intent, flags)
        val input = RemoteInput.Builder(KEY).setLabel(app.getString(R.string.pairing_reply_hint)).build()
        return NotificationCompat.Action
            .Builder(0, app.getString(R.string.pairing_reply), pending)
            .addRemoteInput(input)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false)
            .setShowsUserInterface(false)
            .setAuthenticationRequired(true)
            .build()
    }

    internal companion object {
        /** The pairing channel's id. */
        const val CHANNEL: String = "pairing"

        /** The RemoteInput key of the code, for the receiver ([PairingReplyReceiver]). */
        const val KEY: String = "pairing_code"

        /** The task notification is 1 (TaskService). */
        const val NOTIFICATION_ID: Int = 2

        private const val REQUEST_REPLY = 0
    }
}

private const val REQUEST_OPEN = 1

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
