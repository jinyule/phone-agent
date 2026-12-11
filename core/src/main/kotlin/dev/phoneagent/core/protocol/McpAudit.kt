package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.Clock
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException

/** A fixed refusal as the audit file names it: by [key], never by its text. */
internal interface AuditKey {
    /** The name in the audit file's `text` field. */
    val key: String
}

/**
 * A fixed text a call the phone did not run is answered with, by its [key] in the audit file: the
 * name of its [ClientTexts] field.
 */
internal enum class RefusalText(
    override val key: String,
) : AuditKey {
    QUEUE_FULL("queueFull"),
    PAUSED("paused"),
    NOT_RUN("notRun"),
    BUSY("busy"),
    ;

    /** The text itself, in [texts]. */
    fun of(texts: ClientTexts): String =
        when (this) {
            QUEUE_FULL -> texts.queueFull
            PAUSED -> texts.paused
            NOT_RUN -> texts.notRun
            BUSY -> texts.busy
        }
}

/**
 * The server's audit file of the fixed refusals it answers calls with, [AUDIT_PATH] in the app's
 * storage (ADR 2026-11-13-toolserver §2), apart from any session log: [refused] appends a line
 * before the answer is sent, and an answer whose line could not be written is not sent. A line is
 * a JSON object: `time` (epoch ms), `id` (the request's JSON-RPC id), `tool`, `text` (the
 * [AuditKey.key] of a [RefusalText] or a task-level refusal, never the text) and `taskId` (`null`
 * with no task); never the call's arguments, which may hold what was to be typed. Like the
 * session log, the file stays on the phone (AGENTS.md §6).
 *
 * One audit open at a time per storage: whoever owns [storage] creates it, gives it to the
 * [ClientTasks] on that storage, and closes it before creating the next (the app's server creates
 * one for each start, closed once that start's tasks have ended). Two audits open over the same
 * storage lose lines: one's rewrite replaces the file under the other's open handle.
 * [ClientTasks.close] leaves the audit open, so the refusals of a closing server are written too.
 *
 * Size: the file keeps at least the last [maxLines] lines (10–10,000, else
 * [IllegalArgumentException]) and never more than twice that; past that it is rewritten with the
 * last [maxLines] (a torn last line dropped). A line counts from before it is written, its caller
 * cancelled or not, so a line that failed or was never written only brings the rewrite forward,
 * which counts the file's whole lines anew. A line has reached the OS when [refused] returns (it
 * survives the app being killed), not necessarily the device. Safe to call from any coroutine.
 */
public class McpAudit(
    private val storage: StoragePort,
    private val clock: Clock = Clock.System,
    private val maxLines: Int = DEFAULT_LINES,
) {
    init {
        require(maxLines in MIN_LINES..MAX_LINES) { "maxLines must be in $MIN_LINES..$MAX_LINES, got $maxLines" }
    }

    private val mutex = Mutex()
    private var appender: StorageAppender? = null
    private var lines = 0
    private var closed = false

    /**
     * Appends the line of [call], refused with [text] in [task]; `false` when it could not be
     * written, or the audit is closed.
     */
    internal suspend fun refused(
        call: McpOutcome.Call,
        text: AuditKey,
        task: TaskId?,
    ): Boolean {
        val line =
            buildJsonObject {
                put("time", clock.epochMillis())
                put("id", call.id.toJson())
                put("tool", call.tool)
                put("text", text.key)
                put("taskId", task?.value)
            }
        return mutex.withLock { !closed && written("$line\n".encodeToByteArray()) }
    }

    /**
     * Closes the file for good, after a line being written: later refusals are not written, so not
     * sent either. For the owner, once nothing answers through this audit any more. Idempotent.
     */
    public suspend fun close(): Unit =
        mutex.withLock {
            closed = true
            dropped()
        }

    private suspend fun written(line: ByteArray): Boolean {
        try {
            append(line)
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // Reported as `false`: the refusal is not sent. The appender's state is unknown now,
            // so the next line opens the file anew.
            dropped()
            return false
        }
        return true
    }

    private suspend fun append(line: ByteArray) {
        val open = appender?.takeIf { lines < 2 * maxLines } ?: reopened()
        // Counted before the write: a caller cancelled once the bytes are in (the storage may
        // switch threads) must not leave them uncounted, or the file outgrows its bound.
        lines++
        open.append(line)
    }

    /** The file opened anew for appending, with its last [maxLines] whole lines only. */
    private suspend fun reopened(): StorageAppender {
        dropped()
        val text = storage.read(AUDIT_PATH)?.decodeToString().orEmpty()
        val kept = text.split('\n').dropLast(1).takeLast(maxLines)
        storage.writeAtomically(AUDIT_PATH, kept.joinToString("") { "$it\n" }.encodeToByteArray())
        lines = kept.size
        return storage.openAppender(AUDIT_PATH).also { appender = it }
    }

    /** Defaults. */
    public companion object {
        /** The file keeps the last thousand refusals. */
        public const val DEFAULT_LINES: Int = 1_000
    }

    /** Closes the appender, if one is open. */
    private suspend fun dropped() {
        val open = appender ?: return
        appender = null
        try {
            open.close()
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // A handle that fails to close is as done with as one that closed.
        }
    }
}

/** Where the audit file lives in the app's storage. */
internal val AUDIT_PATH: StoragePath = StoragePath("mcp/audit.jsonl")

private const val MIN_LINES = 10
private const val MAX_LINES = 10_000
