package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.evidenceDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * A run directory (design §5.7) that the harness wrote and `evalJudge` reads: [MANIFEST], [SUMMARY_JSON]
 * and [SUMMARY_MD] at the top, and one directory per run, `<taskId>/<mode>-<n>/` ([evidenceDir]).
 * Anything it cannot read is a [HarnessException] naming the file.
 */
internal class RunFiles(
    val root: Path,
) {
    /**
     * The runs, by task id, then mode, then n. Files at the top are not tasks; anything in a task's
     * directory that is not a run's directory is refused.
     */
    fun runs(): List<RunKey> =
        children(root)
            .filter { it.isDirectory() }
            .flatMap { taskDir ->
                children(taskDir).map { runDir ->
                    val match =
                        RUN_DIR.matchEntire(runDir.name)?.takeIf { runDir.isDirectory() }
                            ?: badFile(runDir, "is not a run directory (<mode>-<n>)")
                    val (mode, n) = match.destructured
                    RunKey(taskDir.name, RunMode.valueOf(mode.uppercase(Locale.ROOT)), n.toInt())
                }
            }.sortedWith(compareBy<RunKey>({ it.taskId }, { it.mode }, { it.n }))

    /** The directory of [run]. */
    fun dirOf(run: RunKey): Path = root.resolve(evidenceDir(run.taskId, run.mode, run.n))

    /** The text of [file]. */
    fun read(file: Path): String = String(bytes(file), Charsets.UTF_8)

    /** The bytes of [file]. */
    fun bytes(file: Path): ByteArray =
        try {
            Files.readAllBytes(file)
        } catch (unreadable: IOException) {
            // Missing or unreadable: the run directory is not what the harness writes.
            throw HarnessException("cannot read $file: ${unreadable.message}", unreadable)
        }

    /** Writes [text] to [file], replacing it. */
    fun write(
        file: Path,
        text: String,
    ) {
        try {
            Files.writeString(file, text)
        } catch (unwritable: IOException) {
            // A judge that cannot write its result must not look like one that did.
            throw HarnessException("cannot write $file: ${unwritable.message}", unwritable)
        }
    }

    private fun children(dir: Path): List<Path> =
        try {
            Files.list(dir).use { listing -> listing.toList() }
        } catch (unlisted: IOException) {
            // Not there or not a directory: nothing can be judged.
            throw HarnessException("cannot list $dir: ${unlisted.message}", unlisted)
        }
}

/** Run [n] (from 1) of the task [taskId] in [mode]. */
internal data class RunKey(
    val taskId: String,
    val mode: RunMode,
    val n: Int,
)

/** The run directory or one of its files is not what the harness writes, or cannot be read or written. */
internal class HarnessException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Fails with [problem] about [file]. */
internal fun badFile(
    file: Path,
    problem: String,
): Nothing = throw HarnessException("$file $problem")

/** What the harness ran with (`Manifest`). */
internal const val MANIFEST: String = "manifest.json"

/** The summary as JSON. */
internal const val SUMMARY_JSON: String = "summary.json"

/** The summary as Markdown. */
internal const val SUMMARY_MD: String = "summary.md"

/** A run's wall clock and the harness's reason it does not count (`RunRecord`). */
internal const val RUN_RECORD: String = "run.json"

/** The phone's session directory: its `session.jsonl` and blobs. */
internal const val PHONE_SESSION: String = "phone-session"

/** In mode A, the PC's session directory. */
internal const val PC_SESSION: String = "pc-session"

/** The device snapshot after setup. */
internal const val DEVICE_BEFORE: String = "device-before.json"

/** The device snapshot once the task ended. */
internal const val DEVICE_AFTER: String = "device-after.json"

/** What the fake server received, one event per line. */
internal const val WEB_EVENTS: String = "web-events.jsonl"

/** The judgment. */
internal const val JUDGMENT: String = "judge.json"

private val RUN_DIR = Regex("([ab])-([1-9][0-9]{0,3})")
