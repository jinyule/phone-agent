package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.DeviceSnapshot
import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.WebEvent
import dev.phoneagent.eval.evidence.evidenceDir
import dev.phoneagent.eval.metrics.Manifest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * What a live batch writes into its run directory [root], a new directory, every text through
 * [redaction] first ([Redaction.clean]): the manifest, each run's record, snapshots, the fake
 * server's events, the pulled logs and audit lines, what a probe's calls returned, and the
 * harness's own log. A file that is not text (a blob
 * of a log) is written as it is, once it holds none of the secrets in any form; one that does is a
 * [HarnessException] and is not written. Nothing is written through a link: every directory is made
 * here, and a file that is already there is a [HarnessException].
 */
internal class RunWriter private constructor(
    val root: Path,
    private val redaction: Redaction,
) {
    private val log = root.resolve(HARNESS_LOG)

    /** Writes the batch's [manifest]. */
    fun manifest(manifest: Manifest): Unit = text(root.resolve(MANIFEST), RunJson.manifest(manifest))

    /** The directory of run [n] of [taskId] in [mode], made empty. */
    fun runDir(
        taskId: String,
        mode: RunMode,
        n: Int,
    ): Path {
        val dir = root.resolve(evidenceDir(taskId, mode, n))
        io(dir, "make") { Files.createDirectories(dir.parent) }
        io(dir, "make") { Files.createDirectory(dir) }
        return dir
    }

    /** Writes [record] into the run directory [dir]. */
    fun record(
        dir: Path,
        record: RunRecord,
    ): Unit = text(dir.resolve(RUN_RECORD), RunJson.runRecord(record))

    /** Writes [snapshot] as [name] ([DEVICE_BEFORE] or [DEVICE_AFTER]) into [dir]. */
    fun snapshot(
        dir: Path,
        name: String,
        snapshot: DeviceSnapshot,
    ): Unit = text(dir.resolve(name), EvidenceJson.snapshot(snapshot))

    /** Writes the fake server's [events] into [dir]. */
    fun webEvents(
        dir: Path,
        events: List<WebEvent>,
    ): Unit = text(dir.resolve(WEB_EVENTS), EvidenceJson.webEvents(events))

    /**
     * Writes a session directory's [files] (by their path in it) as [name] ([PHONE_SESSION],
     * [PC_SESSION]) into [dir]: `.jsonl` and `.json` files as text, the rest as bytes.
     */
    fun session(
        dir: Path,
        name: String,
        files: Map<String, ByteArray>,
    ) {
        val session = dir.resolve(name)
        io(session, "make") { Files.createDirectory(session) }
        for ((path, bytes) in files.toSortedMap()) {
            val file = session.resolve(path).normalize()
            if (!file.startsWith(session)) throw HarnessException("$path is not a path in a session directory")
            io(file.parent, "make") { Files.createDirectories(file.parent) }
            if (TEXT.any { path.endsWith(it) }) text(file, bytes.decodeToString()) else bytes(file, bytes)
        }
    }

    /** Writes what the probe's [calls] of a task returned into [dir] ([PROBE]). */
    fun probe(
        dir: Path,
        calls: List<ProbeCall>,
    ): Unit = text(dir.resolve(PROBE), probeJson(calls))

    /** Writes the tool server's audit lines of a mode A run, [lines], into [dir]. */
    fun audit(
        dir: Path,
        lines: ByteArray,
    ): Unit = text(dir.resolve(MCP_AUDIT), lines.decodeToString())

    /** Appends [line], redacted, to the harness's log. */
    fun log(line: String) {
        val text = redaction.clean(HARNESS_LOG, line) + "\n"
        io(log, "append to") {
            Files.writeString(
                log,
                text,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS,
            )
        }
    }

    private fun text(
        file: Path,
        text: String,
    ) {
        val clean = redaction.clean(file.fileName.toString(), text)
        io(file, "write") { Files.writeString(file, clean, StandardOpenOption.CREATE_NEW) }
    }

    private fun bytes(
        file: Path,
        bytes: ByteArray,
    ) {
        if (redaction.holdsSecret(bytes)) throw HarnessException("${file.fileName} holds a secret; nothing written")
        io(file, "write") { Files.write(file, bytes, StandardOpenOption.CREATE_NEW) }
    }

    companion object {
        /** A new run directory [runId] under [runs], which is made when missing. */
        fun create(
            runs: Path,
            runId: String,
            redaction: Redaction,
        ): RunWriter {
            require(RUN_ID.matches(runId)) { "'$runId' is not a run id" }
            val root = runs.resolve(runId)
            io(runs, "make") { Files.createDirectories(runs) }
            io(root, "make") { Files.createDirectory(root) }
            return RunWriter(root, redaction)
        }
    }
}

private inline fun io(
    file: Path,
    doing: String,
    action: () -> Unit,
) {
    try {
        action()
    } catch (failure: IOException) {
        // The run directory must hold what the batch did: without it, the batch stops.
        throw HarnessException("cannot $doing $file: ${failure.javaClass.simpleName}", failure)
    }
}

/** The tool server's audit lines written while a mode A run ran. */
internal const val MCP_AUDIT: String = "audit.jsonl"

/** The harness's log: the commands it ran, redacted, with their durations and exit codes. */
internal const val HARNESS_LOG: String = "harness.log"

private val TEXT = listOf(".jsonl", ".json")
private val RUN_ID = Regex("[0-9]{8}T[0-9]{6}Z-[a-z0-9]{6}")
