package dev.phoneagent.privileged.helper

import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder

/**
 * The app process' token as the helper holds it: [end] is its death. As a remote Binder does, it
 * throws for a recipient to unlink that is not linked, and counts these in [notLinked].
 */
internal class FakeAppToken(
    private val dead: Boolean = false,
) : Binder() {
    val links = mutableListOf<IBinder.DeathRecipient>()
    var notLinked = 0
        private set

    override fun linkToDeath(
        recipient: IBinder.DeathRecipient,
        flags: Int,
    ) {
        if (dead) throw DeadObjectException()
        links += recipient
    }

    override fun unlinkToDeath(
        recipient: IBinder.DeathRecipient,
        flags: Int,
    ): Boolean {
        if (!links.remove(recipient)) {
            notLinked++
            throw NoSuchElementException("Death link does not exist")
        }
        return true
    }

    fun end() = links.toList().forEach { it.binderDied() }
}
