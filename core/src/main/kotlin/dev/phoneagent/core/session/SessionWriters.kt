package dev.phoneagent.core.session

import dev.phoneagent.core.ports.StoragePath

/**
 * Who may write one session's log in this process ([SessionFiles.writers]): one writer generation
 * at a time. A run that opens or creates the log takes it over ([acquire]); the generation before
 * it, and every store it opened, then writes nothing more. A generation that gives up its own
 * writes ([Writer.revoke]) fences only itself.
 *
 * A write of a generation runs as one [Writer.inFlight] section, from the store's own check to the
 * end of the storage call: an append (stamping, encoding, every system call), an open (reading the
 * log, the atomic rewrite that drops a torn last line, opening the appender), a create. A takeover
 * waits for none of them: while one is in flight it is refused with [SessionBusyException] and
 * changes nothing, so the next run never reads a log that an earlier write may still change, and
 * no earlier write starts once it took over. A generation that only flushes, closes, reads or does
 * not write at all is taken over at once. One monitor holds the check on entry, the count and the
 * takeover, and nothing inside it suspends.
 *
 * In this process only. Every writer of a session directory shares its one [SessionFiles]; another
 * process that writes the same directory is not seen here (phase1 §3.7).
 */
internal class SessionWriters(
    private val dir: StoragePath,
) {
    private val lock = Any()
    private var current: Writer? = null

    /**
     * Takes the log over for a new generation and returns it; the current one is revoked. Throws
     * [SessionBusyException], changing nothing, while the current one has a write in flight.
     */
    fun acquire(): Writer =
        synchronized(lock) {
            val held = current
            if (held != null && held.writes > 0) {
                throw SessionBusyException("session log in $dir: a write of the run before is still under way")
            }
            held?.revokedFor = TAKEN_OVER
            Writer().also { current = it }
        }

    /** One writer generation of the session. */
    inner class Writer {
        /** Writes in flight; guarded by the lock. */
        internal var writes = 0

        /** Why this generation may no longer write, `null` while it may; guarded by the lock. */
        internal var revokedFor: String? = null

        /** Why this generation may no longer write (taken over, given up), or `null` while it may. */
        val revoked: String? get() = synchronized(lock) { revokedFor }

        /**
         * Gives this generation up, and only this one (a later generation keeps writing): no write
         * of it starts from now on; the one in flight runs to its end. Never waits.
         */
        fun revoke() {
            synchronized(lock) { if (revokedFor == null) revokedFor = GIVEN_UP }
        }

        /**
         * Runs [write] as a write of this generation. Refused with [SessionWriteException], [write]
         * not run, once the generation is revoked; else counted in flight until [write] ends,
         * however it ends (a failure, an `Error`, cancellation).
         */
        suspend fun <T> inFlight(
            what: String,
            write: suspend () -> T,
        ): T {
            synchronized(lock) {
                revokedFor?.let { throw SessionWriteException("$what in $dir refused: the log was $it") }
                writes++
            }
            try {
                return write()
            } finally {
                synchronized(lock) { writes-- }
            }
        }
    }
}

private const val TAKEN_OVER = "taken over by a later run"
private const val GIVEN_UP = "given up"
