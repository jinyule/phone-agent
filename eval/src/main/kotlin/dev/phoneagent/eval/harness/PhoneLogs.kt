package dev.phoneagent.eval.harness

import dev.phoneagent.core.ids.SessionId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.protocol.ClientTexts
import dev.phoneagent.core.session.SessionCodec
import dev.phoneagent.core.session.SessionFiles
import dev.phoneagent.core.session.SessionLogException
import dev.phoneagent.core.session.UserMessage
import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AppDir
import dev.phoneagent.eval.device.AppFile
import dev.phoneagent.eval.device.RunAsLs
import dev.phoneagent.eval.device.RunAsTar
import dev.phoneagent.eval.device.appDirNames
import dev.phoneagent.eval.device.ok
import dev.phoneagent.eval.device.sessionIds

/**
 * The app's logs on the phone, read with `run-as` (debug builds only), never through the tool
 * server: the session directories under `files/sessions`, a task's session found by the task its
 * header names, and the tool server's audit log.
 */
internal class PhoneLogs(
    private val adb: Adb,
    private val codec: SessionCodec = SessionCodec(),
) {
    /** The session directories on the phone now. */
    fun sessions(): Set<SessionId> = sessionIds(adb.run(RunAsLs(AppDir.SESSIONS)))

    /**
     * The files of the session of [taskId], by their path in its directory: the one among the
     * sessions not in [before] whose header names [taskId]; `null` when none does. A session made in
     * the meantime whose header cannot be read is skipped: it is not this task's.
     */
    fun session(
        taskId: TaskId,
        before: Set<SessionId>,
    ): Map<String, ByteArray>? =
        (sessions() - before).sortedBy { it.value }.firstNotNullOfOrNull { id ->
            val top = AppFile.Session(id).path
            val files = tarFiles(adb.ok(RunAsTar(AppFile.Session(id))).stdout, top, "the session $id")
            files.takeIf { headerTask(files[SessionFiles.LOG_FILE]) == taskId }
        }

    /**
     * The tasks of the sessions made since [before] that the phone opened for the client named
     * [client]: their first user message is the one the phone writes for that name
     * ([ClientTexts.openedFor]), whole, so a client whose name only holds [client] is another. None
     * when no session is; a session whose log core cannot read, or that has no user message yet, is not.
     */
    fun openedFor(
        client: String,
        before: Set<SessionId>,
    ): List<TaskId> =
        (sessions() - before).sortedBy { it.value }.mapNotNull { id ->
            val top = AppFile.Session(id).path
            val log =
                tarFiles(
                    adb.ok(RunAsTar(AppFile.Session(id))).stdout,
                    top,
                    "the session $id",
                )[SessionFiles.LOG_FILE]
            log?.let { openedTask(it, client) }
        }

    /**
     * The tool server's audit log, `null` while its directory does not list one: a tar of a file that
     * is not there fails only as output that is no tar ([RunAsTar]).
     */
    fun audit(): ByteArray? {
        if (AUDIT_LOG !in appDirNames(adb.run(RunAsLs(AppDir.MCP)), AppDir.MCP)) return null
        val files = tarFiles(adb.ok(RunAsTar(AppFile.McpAudit)).stdout, MCP_DIR, "the audit log")
        return files[AUDIT_LOG] ?: throw HarnessException("the audit log is listed, but its tar holds none")
    }

    private fun openedTask(
        log: ByteArray,
        client: String,
    ): TaskId? {
        val read =
            try {
                codec.read(log)
            } catch (ignoredOther: SessionLogException) {
                // A log core cannot read names no client: not this task's session.
                null
            }
        val first = read?.records?.firstNotNullOfOrNull { it.event as? UserMessage }
        val named = first?.parts == listOf(Part.Text(CLIENT_TEXTS.openedFor(client)))
        return read?.header?.taskId?.takeIf { named }
    }

    private fun headerTask(log: ByteArray?): TaskId? {
        val text = log?.decodeToString()?.substringBefore('\n', missingDelimiterValue = "") ?: return null
        return try {
            codec.decodeHeader(text).taskId
        } catch (ignoredOther: SessionLogException) {
            // A header core cannot read names no task: not this task's session.
            null
        }
    }
}

/** The texts the phone writes in a computer's task: the defaults, which the app does not change. */
private val CLIENT_TEXTS = ClientTexts()

private const val MCP_DIR = "mcp"
private const val AUDIT_LOG = "audit.jsonl"
