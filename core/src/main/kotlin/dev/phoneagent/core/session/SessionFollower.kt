package dev.phoneagent.core.session

import dev.phoneagent.core.ports.StoragePort
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Reads the log in [files] as it grows: each [next] reads the file on from where the last call
 * stopped and returns the records of the lines ended since, checked as [SessionStore.read] checks
 * a whole log; a line still being written comes with a later call. A log read on after every
 * record so costs what it holds, not that many times over.
 *
 * Reads go on from the bytes of whole lines taken so far ([StoragePort.readFrom]'s contract): the
 * bytes after the last line end are neither decoded nor counted until their line has ended. This
 * relies on the bytes before that point staying as they were, which holds for a session log: the
 * store only appends, and a reopen's repair ([SessionStore.open]) cuts only a line not ended, which
 * this never took.
 *
 * Failure: a missing log throws [FileNotFoundException], an unreadable one the storage's
 * [IOException]; neither changes anything, so a later call reads the same bytes again. A log that
 * breaks the format ([SessionLogException]) stays broken: every later call throws that again.
 * Not thread-safe: one caller at a time.
 */
internal class SessionFollower(
    private val files: SessionFiles,
    codec: SessionCodec = SessionCodec(),
) {
    private val decoder = codec.Follower()
    private var broken: SessionLogException? = null

    /** The records appended since the last call, in seq order. */
    suspend fun next(): List<SessionRecord> {
        broken?.let { throw it }
        val bytes =
            files.storage.readFrom(files.log, decoder.taken)
                ?: throw FileNotFoundException("no session log at ${files.log}")
        return decoded(bytes)
    }

    private fun decoded(bytes: ByteArray): List<SessionRecord> =
        try {
            decoder.take(bytes)
        } catch (corrupted: SessionLogException) {
            // The decoder may have taken the lines before the bad one: it cannot go on.
            broken = corrupted
            throw corrupted
        }
}
