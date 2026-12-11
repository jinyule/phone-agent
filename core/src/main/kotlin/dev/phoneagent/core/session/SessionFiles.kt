package dev.phoneagent.core.session

import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort

/**
 * Where one session lives: `<dir>/session.jsonl` and `<dir>/blobs/` (the same layout as replay
 * fixtures, engineering-baseline §3.2).
 *
 * It also holds who may write the log ([writers]): in one process a session directory has one
 * [SessionFiles], which every run of the session uses (the app's task keeps one for all its runs),
 * so a later run's takeover fences the runs before it. A second [SessionFiles] for the same
 * directory would not see the first one's writers.
 *
 * @property storage the storage port.
 * @property dir the session directory.
 */
public class SessionFiles(
    public val storage: StoragePort,
    public val dir: StoragePath,
) {
    /** The log file. */
    public val log: StoragePath = dir.resolve(LOG_FILE)

    /** The session's blob store. */
    public val blobs: BlobStore = BlobStore(storage, dir.resolve(BLOBS_DIR))

    /** The writer generations of the log in this process ([SessionStore.open] and `create` take it over). */
    internal val writers: SessionWriters = SessionWriters(dir)

    /** File names. */
    public companion object {
        /** Name of the log file inside the session directory. */
        public const val LOG_FILE: String = "session.jsonl"

        /** Name of the blob directory inside the session directory. */
        public const val BLOBS_DIR: String = "blobs"
    }
}
