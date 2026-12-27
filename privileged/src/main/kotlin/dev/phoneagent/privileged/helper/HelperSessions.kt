package dev.phoneagent.privileged.helper

import dev.phoneagent.privileged.handoff.HandoffBundles
import dev.phoneagent.privileged.helper.HelperLifecycle.Outcome

/**
 * Numbers the handoffs the app accepted, from 1, and watches the app process of the last one:
 * [died] is told the session whose process has ended. Threads as for [AppDeathWatch].
 */
internal class HelperSessions(
    died: (session: Int) -> Unit,
) {
    private val appDeath = AppDeathWatch(died)
    private var last = 0

    /** Begins the session of an accepted handoff: the process [reply]'s token came from is watched from now on. */
    fun begin(reply: HandoffBundles.Reply.Accepted): Outcome.Accepted {
        val session = ++last
        appDeath.watch(session, reply.token)
        return Outcome.Accepted(session, reply.nextNonce)
    }
}
