package dev.phoneagent.core.model.chatgpt

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.SecureRandom

/**
 * This install's host id, from [store]: generated and saved only when none was saved, one caller
 * at a time. A saved id that cannot be read, or is not a host id, fails the sign-in (try later)
 * rather than being replaced: a new id would make the install look like another host.
 */
internal class HostIds(
    private val store: HostIdStore,
    private val random: SecureRandom,
) {
    private val lock = Mutex()

    /** The host id, or `null` when it cannot be had now. */
    suspend fun current(): HostId? =
        lock.withLock {
            val saved =
                try {
                    Saved(store.read())
                } catch (ignoredUnreadable: IOException) {
                    // Not now; never a reason to make a new one.
                    null
                }
            when {
                saved == null -> null
                saved.text == null -> HostId.generate(random).takeIf { written(it) }
                else -> HostId.parse(saved.text)
            }
        }

    private suspend fun written(id: HostId): Boolean =
        try {
            store.write(id.value)
            true
        } catch (ignoredUnsaved: IOException) {
            // Unsaved, it is not used: the next sign-in tries again.
            false
        }

    /** What a read gave: [text] `null` when nothing was saved. */
    private class Saved(
        val text: String?,
    )
}
