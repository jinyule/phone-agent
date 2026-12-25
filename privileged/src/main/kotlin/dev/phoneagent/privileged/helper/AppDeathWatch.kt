package dev.phoneagent.privileged.helper

import android.os.IBinder
import android.os.RemoteException
import android.util.Log

/**
 * Tells [died] the session whose app process has ended. One process at a time, that of the last
 * [watch]: its token is held until the next one, because a death link ends, without a word, when
 * nothing in this process holds the remote Binder it was made on. The token before it is unlinked,
 * so its death is not told; one already being told still is, with its own session.
 *
 * [watch] is called on the helper's handler thread only. [died] is called on a Binder thread, or on
 * the caller's when the process had ended before it could be watched.
 */
internal class AppDeathWatch(
    private val died: (session: Int) -> Unit,
) {
    private class Watched(
        val token: IBinder,
        val recipient: IBinder.DeathRecipient,
    )

    private var watched: Watched? = null

    /** Watches the process [token] came from, as that of [session]. */
    fun watch(
        session: Int,
        token: IBinder,
    ) {
        watched?.let(::unlink)
        watched = null
        val recipient = IBinder.DeathRecipient { died(session) }
        try {
            token.linkToDeath(recipient, 0)
        } catch (e: RemoteException) {
            Log.w(TAG, "app died during the handoff", e)
            died(session)
            return
        }
        watched = Watched(token, recipient)
    }

    private fun unlink(before: Watched) {
        try {
            before.token.unlinkToDeath(before.recipient, 0)
        } catch (e: NoSuchElementException) {
            // Its link is gone already, which is what was asked for; the next process is watched all the same.
            Log.w(TAG, "the app process before was no longer watched", e)
        }
    }

    private companion object {
        const val TAG = "PhoneAgentHelper"
    }
}
