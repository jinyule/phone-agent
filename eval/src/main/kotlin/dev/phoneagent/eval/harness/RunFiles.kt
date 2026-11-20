package dev.phoneagent.eval.harness

import dev.phoneagent.eval.evidence.RunMode
import dev.phoneagent.eval.evidence.evidenceDir
import dev.phoneagent.eval.task.boundedYaml
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * A run directory (design §5.7) that the harness wrote and `evalJudge` reads: [MANIFEST], [SUMMARY_JSON]
 * and [SUMMARY_MD] at the top, and one directory per run, `<taskId>/<mode>-<n>/` ([evidenceDir]).
 * Anything it cannot read is a [HarnessException] naming the file.
 *
 * A run directory may come from elsewhere, so no symbolic link under [root] is followed: a link at
 * the top, as a task's or a run's directory, as one of a run's directories or files, or where a
 * result is written, fails as a [HarnessException], before anything is read through it or written.
 * Every link found is refused; a run directory changed while it is judged is not defended against
 * (design §2.3), as nothing else writes to it then. A hard link is read as an ordinary file. A
 * result replaces the directory entry by a rename from a new file beside it, so a file that the
 * entry shared with a hard link stays as it was. [root] itself may be a link; it is the directory
 * chosen.
 *
 * A file is read only when it is a regular file of at most [limit] bytes, as its attributes, read
 * without following a link, say: a pipe or a device would leave the judge waiting, and a huge file
 * would fill its memory. The limit is checked once, when it is made ([FileLimit]).
 */
internal class RunFiles(
    val root: Path,
    private val limit: FileLimit = FileLimit(DEFAULT_MAX_FILE_BYTES),
) {
    /**
     * The runs, by task id, then mode, then n. Files at the top are not tasks; anything in a task's
     * directory that is not a run's directory is refused.
     */
    fun runs(): List<RunKey> =
        children(root)
            .filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }
            .flatMap { taskDir ->
                children(taskDir).map { runDir ->
                    val match =
                        RUN_DIR.matchEntire(runDir.name)?.takeIf { runDir.isDirectory(LinkOption.NOFOLLOW_LINKS) }
                            ?: badFile(runDir, "is not a run directory (<mode>-<n>)")
                    val (mode, n) = match.destructured
                    RunKey(taskDir.name, RunMode.valueOf(mode.uppercase(Locale.ROOT)), n.toInt())
                }
            }.sortedWith(compareBy<RunKey>({ it.taskId }, { it.mode }, { it.n }))

    /** The directory of [run]. */
    fun dirOf(run: RunKey): Path = root.resolve(evidenceDir(run.taskId, run.mode, run.n))

    /** Whether [file] is there, itself and not through a link. */
    fun exists(file: Path): Boolean = Files.exists(unlinked(file), LinkOption.NOFOLLOW_LINKS)

    /** The text of [file]. */
    fun read(file: Path): String = String(bytes(file), Charsets.UTF_8)

    /** The bytes of [file]. */
    fun bytes(file: Path): ByteArray {
        unlinked(file)
        // Missing or unreadable: the run directory is not what the harness writes.
        val attributes =
            io(file, "read") { Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
        if (!attributes.isRegularFile) badFile(file, "is not a regular file")
        val size = attributes.size()
        val most = "more than the ${limit.bytes} a run directory's file may have"
        if (size > limit.bytes) badFile(file, "has $size bytes, $most")
        return io(file, "read") { Files.readAllBytes(file) }
    }

    /**
     * Writes [text] to [file], replacing it. On a POSIX file system a new file gets what the umask
     * leaves of `rw-rw-rw-`, as a plain write gives, and a file written over keeps its permissions,
     * read-only ones too. The new file beside it is written while its owner may write it, then given
     * those permissions, then renamed over [file]. A failure names [file] and the exception.
     */
    fun write(
        file: Path,
        text: String,
    ) {
        unlinked(file)
        val posix = POSIX in file.fileSystem.supportedFileAttributeViews()
        val earlier = if (posix && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) modeOf(file) else null
        // A judge that cannot write its result must not look like one that did.
        val temp = io(file, "write") { newBeside(file, posix) }
        try {
            replace(file, temp, text, if (posix) earlier ?: modeOf(temp) else null)
        } catch (unwritten: HarnessException) {
            // The new file never became the result; take it away and report the result unwritten.
            removeQuietly(temp)
            throw unwritten
        }
    }

    /** A new empty file beside [file]; asked for as `rw-rw-rw-` on POSIX, which the umask then narrows. */
    private fun newBeside(
        file: Path,
        posix: Boolean,
    ): Path {
        val prefix = ".${file.name}-"
        return if (posix) {
            Files.createTempFile(file.parent, prefix, TEMP_SUFFIX, PosixFilePermissions.asFileAttribute(ANYONE_RW))
        } else {
            Files.createTempFile(file.parent, prefix, TEMP_SUFFIX)
        }
    }

    /** The permissions of [file], itself and not through a link. */
    private fun modeOf(file: Path): Set<PosixFilePermission> =
        io(file, "write") { Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS) }

    /** [temp], holding [text] and then with [mode] (none off POSIX), renamed over [file]. */
    private fun replace(
        file: Path,
        temp: Path,
        text: String,
        mode: Set<PosixFilePermission>?,
    ) {
        // The owner writes the content whatever the result's permissions are; they come after.
        if (mode != null) setMode(file, temp, mode + PosixFilePermission.OWNER_WRITE)
        io(file, "write") { Files.writeString(temp, text) }
        if (mode != null) setMode(file, temp, mode)
        io(file, "write") { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE) }
    }

    private fun children(dir: Path): List<Path> {
        // Not there or not a directory: nothing can be judged.
        val listed = io(dir, "list") { Files.list(dir).use { listing -> listing.toList() } }
        listed.firstOrNull(Files::isSymbolicLink)?.let { badFile(it, LINK) }
        return listed
    }

    /** [file], once it is known to be under [root] with no link on the way, [file] included. */
    private fun unlinked(file: Path): Path {
        val relative = root.relativize(file)
        if (!file.startsWith(root) || relative.any { it.toString() == ".." }) badFile(file, "is not under $root")
        relative.runningFold(root) { at, name -> at.resolve(name) }.drop(1).firstOrNull(Files::isSymbolicLink)?.let {
            badFile(it, LINK)
        }
        return file
    }
}

/**
 * The text of [file] from the checkout, read whole: the rules Markdown, a reviewed document of core's
 * that has no size limit of its own and is read line by line once (design §2.2).
 */
internal fun checkoutText(file: Path): String =
    // Missing or unreadable: there is nothing to judge against.
    String(io(file, "read") { Files.readAllBytes(file) }, Charsets.UTF_8)

/**
 * The text of the YAML [file] from the checkout (a device profile), within a task file's budget of
 * 262,144 bytes ([boundedYaml]): a longer one fails with an InvalidEvalFilesException once one byte
 * more is read to tell, and the rest is not read.
 */
internal fun checkoutYaml(file: Path): String =
    // Missing or unreadable: there is nothing to judge against.
    io(file, "read") { boundedYaml(file) }

/** [action] on [file], its IOException a [HarnessException] that it cannot [doing] [file]. */
private inline fun <T> io(
    file: Path,
    doing: String,
    action: () -> T,
): T =
    try {
        action()
    } catch (failed: IOException) {
        // The callers say what a failure means for the run directory.
        throw HarnessException("cannot $doing $file: $failed", failed)
    }

/**
 * The most bytes a run directory's file may have: positive, or [IllegalArgumentException] when it is
 * made. OfflineJudge makes it from its maxFileBytes when it is made, and hands it to each [RunFiles]
 * as it is.
 */
@JvmInline
internal value class FileLimit(
    val bytes: Long,
) {
    init {
        require(bytes > 0) { "maxFileBytes must be positive, got $bytes" }
    }
}

/** Gives [temp], the new file for [file], [mode]. */
private fun setMode(
    file: Path,
    temp: Path,
    mode: Set<PosixFilePermission>,
) {
    io(file, "write") { Files.setPosixFilePermissions(temp, mode) }
}

private fun removeQuietly(temp: Path) {
    try {
        Files.deleteIfExists(temp)
    } catch (ignoredLeftOver: IOException) {
        // A hidden .tmp file is left; the failure being reported is the write's.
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

/**
 * The largest file of a run directory the judge reads by default. A run's largest file is its log,
 * a few MiB at the step limit even with whole screens in every result; this is far above that,
 * and bounds what one file of a broken run directory takes of the judge's memory.
 */
internal const val DEFAULT_MAX_FILE_BYTES: Long = 64L * 1024 * 1024

private const val POSIX = "posix"
private const val TEMP_SUFFIX = ".tmp"
private val ANYONE_RW = PosixFilePermissions.fromString("rw-rw-rw-")
private val RUN_DIR = Regex("([ab])-([1-9][0-9]{0,3})")
private const val LINK = "is a symbolic link; the judge follows none in a run directory"
