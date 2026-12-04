package dev.phoneagent.core.session

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Append-only writer of one session's `session.jsonl` (phase1 §3.9, D13); see [SessionFiles]
 * for the layout.
 *
 * Durability: [append] hands the line to the OS (it survives a process kill); [flush] forces it
 * to the device. Callers flush before every model request and before every write action, and
 * do neither when [flush] throws [SessionFlushException].
 *
 * Failure: after any [SessionWriteException] or [SessionFlushException], or any other exception
 * from the storage while writing, the store is failed and every later [append] / [flush] throws
 * [SessionWriteException]; reopen with [open], which repairs a torn last line. Arguments that
 * break a rule ([append]'s [IllegalArgumentException]) are rejected before anything is written
 * and do not fail the store. Methods are safe to call from any coroutine and are serialized
 * internally.
 *
 * Ownership: in this process one writer generation of a session writes its log at a time
 * (`SessionWriters`, held by [SessionFiles]). [open] and [create] take the log over for a new
 * generation, fencing every store of the one before; they are refused with [SessionBusyException]
 * while a write of it is still in flight. An append, from the store's checks to the end of its
 * system calls, and an open, from reading the log to opening the appender (the rewrite that drops
 * a torn line included), are such writes. A flush is not (it adds no bytes): it is refused once the
 * store's generation was fenced, and one that returns after the fence throws
 * [SessionFlushException], so its caller sends and does nothing on it.
 *
 * Cancellation: an [append] or [flush] that is cancelled while it waits for the store, or that
 * is called from an already cancelled coroutine, writes nothing and throws
 * `CancellationException`. Once the write itself has started it runs to completion and the
 * record is counted, so the file never holds a record the store did not count; the caller may
 * still see `CancellationException` afterwards (the coroutine was cancelled meanwhile). Cleanup
 * code therefore decides from [records] or [lastSeq] whether a record was written, never from
 * the exception, and writes after cancellation (stop handling) inside
 * `withContext(NonCancellable)`.
 *
 * Giving up ([abandon]): a runtime that stops waiting for its own writes fences its generation,
 * and only that one. The write in flight at that moment runs to its end; every later [append] and
 * [flush], those already waiting for the store included, throws [SessionWriteException] and writes
 * nothing, through this store or any other of the generation.
 */
public class SessionStore private constructor(
    private val codec: SessionCodec,
    private val clock: Clock,
    loaded: SessionLog,
    private val appender: StorageAppender,
    /** The writer generation this store writes as; a reopen of the log in the same run keeps it. */
    internal val writer: SessionWriters.Writer,
) {
    /** The session's header. */
    public val header: SessionHeader = loaded.header
    private var lastSeqValue = loaded.lastSeq
    private val mutex = Mutex()
    private val recordList = loaded.records.toMutableList()
    private val invariants = SessionInvariants.after(loaded.records)
    private var failure: String? = null
    private var closed = false

    /** Seq of the last record in the log, including skipped ignorable records; 1 (`task/start`) after [create]. */
    public val lastSeq: Long get() = lastSeqValue

    /** Every known record, loaded and appended, in seq order. A copy; safe to keep. */
    public suspend fun records(): List<SessionRecord> = mutex.withLock { recordList.toList() }

    /**
     * Appends [event] as the next record, stamped with the clock. [sources] and a
     * [SurfaceOp.Replace] range must point to earlier records, and the record must keep the
     * rules of [SessionInvariants] (else [IllegalArgumentException], nothing written). Throws
     * [SessionWriteException] when the store is failed, its generation fenced, or the write
     * fails. See the class comment for cancellation.
     */
    public suspend fun append(
        event: SessionEvent,
        surfaceOp: SurfaceOp = SurfaceOp.Append,
        sources: List<Long> = emptyList(),
    ): SessionRecord =
        locked {
            writer.inFlight("append to session ${header.sessionId}") {
                val record = SessionRecord(lastSeqValue + 1, clock.epochMillis(), event, surfaceOp, sources)
                invariants.violation(record)?.let { throw IllegalArgumentException("seq ${record.seq}: $it") }
                val line = (codec.encode(record) + "\n").encodeToByteArray()
                withContext(NonCancellable) {
                    writing("append of seq ${record.seq}", ::SessionWriteException) { appender.append(line) }
                    lastSeqValue = record.seq
                    recordList += record
                    invariants.accept(record)
                }
                record
            }
        }

    /**
     * Forces every appended record to the device. Throws [SessionWriteException] when the store
     * is failed or its generation fenced, [SessionFlushException] when the flush fails or returns
     * after the generation was fenced (the records may be on the device; the caller still sends
     * and does nothing on it).
     */
    public suspend fun flush(): Unit =
        locked {
            fenced()?.let { reason ->
                throw SessionWriteException("session ${header.sessionId} is not writable: the log was $reason")
            }
            withContext(NonCancellable) {
                writing("flush after seq $lastSeqValue", ::SessionFlushException) { appender.sync() }
                fenced()?.let { reason ->
                    failure = "flush after seq $lastSeqValue ended after the log was $reason"
                    throw SessionFlushException("session ${header.sessionId}: $failure")
                }
            }
        }

    /**
     * Gives the store's generation up (see the class comment): nothing written after this call
     * reaches the file, except the write in flight now. Never waits; [records] and [close] work
     * as before.
     */
    internal fun abandon() {
        writer.revoke()
    }

    /** Why this store's generation may write no more, or `null` while it may. */
    private fun fenced(): String? = writer.revoked

    /**
     * Closes the file without flushing. Later appends throw [SessionWriteException]. Closing a
     * closed store does nothing.
     */
    public suspend fun close(): Unit =
        withContext(NonCancellable) {
            mutex.withLock {
                if (failure == null) failure = "store closed"
                if (!closed) {
                    closed = true
                    appender.close()
                }
            }
        }

    /**
     * Runs [block] holding the lock, if the store is not failed. Waiting for the lock is
     * cancellable, and a caller cancelled by the time it holds the lock does not run [block].
     * Whether the generation was fenced is checked in [block], holding the lock: a write that
     * waited for it meanwhile does not run either.
     */
    private suspend fun <T> locked(block: suspend () -> T): T {
        mutex.lock()
        try {
            currentCoroutineContext().ensureActive()
            failure?.let { throw SessionWriteException("session ${header.sessionId} is not writable: $it") }
            return block()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Runs one storage write. Any exception fails the store and propagates: an [IOException] wrapped
     * by [wrap], anything else (a storage bug, cancellation) unchanged.
     */
    private suspend fun writing(
        what: String,
        wrap: (String, IOException) -> SessionLogException,
        write: suspend () -> Unit,
    ) {
        var done = false
        try {
            write()
            done = true
        } catch (io: IOException) {
            failure = "$what failed: ${io.message}"
            throw wrap("session ${header.sessionId}: $failure", io)
        } finally {
            if (!done && failure == null) failure = "$what did not complete"
        }
    }

    /**
     * A reopened session: the store to continue in and what was read.
     *
     * @property store appends after the last record.
     * @property log the records as read; [SessionLog.truncatedTail] tells whether a torn line was dropped.
     */
    public class Opened(
        public val store: SessionStore,
        public val log: SessionLog,
    )

    /** Factories. */
    public companion object {
        /**
         * Starts a new session log in [files], in the current format version: the header and
         * [start] as record 1, in one atomic and durable write, so every log names its task
         * settings from the start. Acquiring the appender is the last step, so no later failure
         * can leak it. Takes the log over (see the class comment) only once no log exists there, so
         * creating an existing session fences none of its writers. Throws [SessionWriteException]
         * if a log already exists there or the write fails.
         */
        public suspend fun create(
            files: SessionFiles,
            sessionId: SessionId,
            taskId: TaskId,
            start: TaskStarted,
            clock: Clock,
        ): SessionStore {
            val codec = SessionCodec()
            val (storage, path) = files.storage to files.log
            val now = clock.epochMillis()
            val header =
                SessionHeader(version = codec.currentVersion, sessionId = sessionId, taskId = taskId, createdAt = now)
            val first = SessionRecord(1, now, start)
            val lines = (codec.encodeHeader(header) + "\n" + codec.encode(first) + "\n").encodeToByteArray()
            if (writing(path, "create") { storage.exists(path) }) {
                throw SessionWriteException("session log $path already exists")
            }
            val writer = files.writers.acquire()
            return writer.inFlight("create of $path") {
                writing(path, "create") { storage.writeAtomically(path, lines) }
                val appender = writing(path, "create") { storage.openAppender(path) }
                SessionStore(codec, clock, SessionLog(header, listOf(first)), appender, writer)
            }
        }

        /**
         * Reopens the log in [files] for appending, taking it over for a new writer generation
         * first (see the class comment). A torn last line is removed from the file (atomic rewrite
         * of the valid prefix) and reported in [Opened.log]. Acquiring the appender is the last
         * step. Throws [SessionBusyException] while a write of the generation before is in flight
         * (nothing changed, nothing read), what [read] throws, [UnsupportedSessionVersionException]
         * for a log not in [SessionCodec.currentVersion], and [SessionWriteException] when the
         * repair or opening fails.
         *
         * No stop is final: every readable log can be continued. The store continues from the state
         * the log left, under the rules of `SessionInvariants` (`RunRules`): after a log that ends
         * with `turn/end(STOPPED)` it accepts only `task/stopped` next, after any `task/stopped`
         * only `session/resumed`, and after any stop or resume nothing that runs before the user's
         * input.
         *
         * Recovery (the runtime's, phase1 §3.7) decides what to write from the whole of
         * [Opened.log], never from the last stop's cause alone (a SHUTDOWN may already have been
         * resumed; a USER stop may have been followed by a new run that then crashed): the last
         * `task/stopped` and whether a `session/resumed` came after it; whether a new run started
         * after it, a turn the user's input opened, and was cut; an unfinished stop; an open step
         * or turn; calls that need a result and have none. It then writes, in this order, the only
         * one the store accepts:
         * 1. a result for each call that needs one and has none (the tool calls of every
         *    `assistant/message` and every `tool/call`): NOT_STARTED without a `tool/started`,
         *    OUTCOME_UNKNOWN with one;
         * 2. `step/end` for an open step;
         * 3. `turn/end` for an open turn;
         * 4. `task/stopped(ERROR)` after a `turn/end(STOPPED)` that has no `task/stopped` (an
         *    unfinished stop);
         * 5. `session/resumed`, after which the task waits for the user's input.
         *
         * [Opened.log] is what was read; later appends do not change it.
         */
        public suspend fun open(
            files: SessionFiles,
            clock: Clock,
            codec: SessionCodec = SessionCodec(),
        ): Opened = openAs(files.writers.acquire(), files, clock, codec)

        /**
         * Opens the log in [files] again as [writer], the generation of the store that failed (as
         * [open] does otherwise): its stores stay fenced together. Throws [SessionWriteException]
         * when that generation was fenced, and what [open] throws.
         */
        internal suspend fun reopen(
            writer: SessionWriters.Writer,
            files: SessionFiles,
            clock: Clock,
        ): Opened = openAs(writer, files, clock, SessionCodec())

        /** Reads, repairs and opens the log as one write of [writer]. */
        private suspend fun openAs(
            writer: SessionWriters.Writer,
            files: SessionFiles,
            clock: Clock,
            codec: SessionCodec,
        ): Opened =
            writer.inFlight("open of ${files.log}") {
                val (storage, path) = files.storage to files.log
                val bytes = readBytes(storage, path)
                val log = codec.read(bytes)
                val version = log.header.version
                val current = codec.currentVersion
                if (version != current) throw UnsupportedSessionVersionException(version, current..current)
                log.truncatedTail?.let { tail ->
                    writing(path, "repair") { storage.writeAtomically(path, bytes.copyOf(bytes.size - tail.bytes)) }
                }
                val appender = writing(path, "reopen") { storage.openAppender(path) }
                Opened(SessionStore(codec, clock, log, appender, writer), log)
            }

        /**
         * Reads the log in [files] without modifying it; older versions are migrated in memory.
         * Throws [SessionCorruptedException], [UnknownEventTypeException],
         * [UnsupportedSessionVersionException], or [IOException] when the file is missing or unreadable.
         */
        public suspend fun read(
            files: SessionFiles,
            codec: SessionCodec = SessionCodec(),
        ): SessionLog = codec.read(readBytes(files.storage, files.log))

        private suspend fun readBytes(
            storage: StoragePort,
            path: StoragePath,
        ): ByteArray = storage.read(path) ?: throw FileNotFoundException("no session log at $path")

        /** Runs one storage call, reporting its [IOException] as a [SessionWriteException]. */
        private inline fun <T> writing(
            path: StoragePath,
            what: String,
            call: () -> T,
        ): T =
            try {
                call()
            } catch (io: IOException) {
                throw SessionWriteException("cannot $what $path: ${io.message}", io)
            }
    }
}
