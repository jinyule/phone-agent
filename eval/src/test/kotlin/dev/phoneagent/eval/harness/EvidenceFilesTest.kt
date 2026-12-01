package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.makeNamedPipe
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * The files of a run directory the judge reads, on disk: each must be a regular file, and no
 * larger than a run's file can be, before a byte of it is read.
 */
class EvidenceFilesTest {
    @TempDir
    lateinit var root: Path

    private val judge = OfflineJudge(TASKS, DEVICES, POLICY_RULES)

    @Test
    fun aRunJsonThatIsAPipeFailsAtOnceInsteadOfWaitingForAWriter() {
        assumeTrue(POSIX, "mkfifo needs a POSIX file system")
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        val record = dir.resolve(RUN_RECORD)
        Files.delete(record)
        makeNamedPipe(record)
        val failure = AtomicReference<Throwable?>()
        val judging = Thread({ failure.set(runCatching { judge.judge(root) }.exceptionOrNull()) }, "pipe-judge")
        judging.isDaemon = true
        judging.start()
        judging.join(JOIN_MILLIS)
        val waiting = judging.isAlive
        // A judge waiting to open the pipe gets end of file once a writer opens and closes it.
        if (waiting) FileOutputStream(record.toFile()).close()
        judging.join(JOIN_MILLIS)
        assertEquals(false to "$record is not a regular file", waiting to failure.get()?.message)
    }

    @Test
    fun aFileLargerThanARunsFileCanBeIsRefusedUnread() {
        val dir = RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        val after = dir.resolve(DEVICE_AFTER)
        // Sparse: it takes no room, and the judge must not read it to refuse it.
        RandomAccessFile(after.toFile(), "rw").use { it.setLength(CAP + 1) }
        val failure = runCatching { judge.judge(root) }.exceptionOrNull()
        assertEquals(
            "$after has ${CAP + 1} bytes, more than the $CAP a run directory's file may have",
            failure?.message,
        )
    }

    @Test
    fun aFileOfExactlyTheLimitIsRead() {
        RunDirWriter(root).run(READ_TASK, answered("Android 16"))
        val largest =
            Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).toList() }.maxBy(Files::size)
        val size = Files.size(largest)
        val outcomes =
            listOf(size, size - 1).map { cap ->
                runCatching { OfflineJudge(TASKS, DEVICES, POLICY_RULES, maxFileBytes = cap).judge(root) }
                    .fold({
                        it.runs
                            .single()
                            .outcome.name
                    }, { it.message })
            }
        assertEquals(
            listOf("SUCCESS", "$largest has $size bytes, more than the ${size - 1} a run directory's file may have"),
            outcomes,
        )
    }

    @Test
    fun theLimitMustBePositiveWhenTheJudgeIsMade() {
        // Before any run directory is judged: a configuration error fails where it is loaded.
        val failure = runCatching { OfflineJudge(TASKS, DEVICES, POLICY_RULES, maxFileBytes = 0) }
        assertEquals("maxFileBytes must be positive, got 0", failure.exceptionOrNull()?.message)
    }
}

private val POSIX = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

/** The largest file of a run directory the judge reads by default. */
private const val CAP = DEFAULT_MAX_FILE_BYTES
private const val JOIN_MILLIS = 3_000L
