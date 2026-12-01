package dev.phoneagent.app.setup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/**
 * The pairing notification's inline reply (design §3.1). Not exported: only the notification's
 * explicit PendingIntent reaches it. It hands what was typed to the setup and holds the broadcast
 * ([goAsync]) until the pairing ended or [SetupConfig.replyBudgetMs] passed; the process may have
 * been started for it, so the setup searches for the port then (design §2.4). What was typed is
 * read from the reply's results only, and goes nowhere else: no log, no extra, no disk.
 */
internal class PairingReplyReceiver(
    /** The pairing to hand the reply to; the system makes this receiver with the process's. */
    private val pairingOf: (Context) -> PairingFlow = { SetupCoordinator.of(it).pairing },
) : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(PairingNotifier.KEY) ?: return
        val pending = goAsync()
        pairingOf(context).reply(typed) { pending.finish() }
    }
}
