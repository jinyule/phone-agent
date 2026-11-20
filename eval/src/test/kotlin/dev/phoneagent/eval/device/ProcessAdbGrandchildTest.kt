package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * [ProcessAdb] when what the adb process started outlives it and holds its stdin, stdout and stderr,
 * as an adb server it forks would: a fake adb, a `/bin/sh` script, waits on a `sleep` of its own. Run
 * still returns by its deadline, the threads reading the outputs end once the sleep does, and a request
 * of more than [MAX_STDIN_BYTES], the harness's own limit on a stdin (one of 4097 bytes and one larger
 * than a pipe's 64 KiB), fails when its command is made, before adb starts. The sleep ends by itself
 * within seconds; no process gets a signal but the one [ProcessAdb.run] destroys.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ProcessAdbGrandchildTest {
    @TempDir
    lateinit var dir: File

    private val marker by lazy { File(dir, "started") }

    @Test
    fun `a grandchild holding the pipes holds up neither run nor the end of its threads`() {
        val adb = warmed(grandchildFake())
        val before = pipeThreads()
        val command = ContentWriteStdin(ByteArray(MAX_STDIN_BYTES))
        val started = System.nanoTime()
        val failure = runCatching { adb.run(command) }.exceptionOrNull()
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        val end = System.nanoTime() + THREADS_END_WITHIN.toNanos()
        while ((pipeThreads() - before).isNotEmpty() && System.nanoTime() < end) Thread.sleep(POLL_MS)
        assertEquals(
            listOf(AdbException::class.java, "${command.line} did not end within $DEADLINE", true, emptySet<Thread>()),
            listOf(failure?.javaClass, failure?.message, elapsed < RETURNS_WITHIN, pipeThreads() - before),
            "after $elapsed: $failure",
        )
    }

    @Test
    fun `a request past the harness's stdin limit fails before adb starts`() {
        val adb = warmed(grandchildFake())
        val sizes = listOf(MAX_STDIN_BYTES + 1, PIPE_BUFFER + 1)
        val outcomes =
            sizes.map { size ->
                marker.delete()
                val started = System.nanoTime()
                val failure = runCatching { adb.run(ContentWriteStdin(ByteArray(size))) }.exceptionOrNull()
                val elapsed = Duration.ofNanos(System.nanoTime() - started)
                listOf(failure?.javaClass, failure?.message, elapsed < RETURNS_WITHIN, marker.exists())
            }
        assertEquals(
            sizes.map { size ->
                listOf(IllegalArgumentException::class.java, tooBig(size), true, false)
            },
            outcomes,
        )
    }

    /** A fake adb that leaves [marker] and waits on a sleep of its own, which inherits its three pipes. */
    private fun grandchildFake(): File {
        assumeTrue(File("/bin/sh").canExecute(), "no /bin/sh to run a fake adb with")
        return File(dir, "adb").apply {
            writeText("#!/bin/sh\ncase \"$*\" in *dumpsys*) exit 0;; esac\ntouch '$marker'\nsleep $GRANDCHILD_S\n")
            check(setExecutable(true)) { "cannot make $this executable" }
        }
    }

    /**
     * [fake] as [ProcessAdb] with [DEADLINE], once run through its `dumpsys` branch: the first start of a
     * new script is slow.
     */
    private fun warmed(fake: File): ProcessAdb {
        val warm = ProcessAdb(fake.toPath(), SERIAL, Duration.ofSeconds(WARM_S)).run(DumpsysWindowFocus)
        check(warm.exitCode == 0 && !marker.exists()) { "the warm-up ran the fake's task: $warm" }
        return ProcessAdb(fake.toPath(), SERIAL, DEADLINE)
    }

    private fun pipeThreads(): Set<Thread> =
        Thread
            .getAllStackTraces()
            .keys
            .filter { it.isAlive && it.name == "adb-pipe" }
            .toSet()

    private fun tooBig(size: Int): String =
        "a request of $size bytes is more than $MAX_STDIN_BYTES, the harness's own limit on a stdin"
}

private const val SERIAL = "emulator-5554"
private const val GRANDCHILD_S = 2L
private const val WARM_S = 10L
private const val POLL_MS = 20L

/** What a pipe's buffer holds on Linux and macOS; a bigger write waits for its reader. */
private const val PIPE_BUFFER = 64 * 1024

private val DEADLINE = Duration.ofMillis(200)

/** The deadline and a margin for a loaded machine, well short of the grandchild's [GRANDCHILD_S]. */
private val RETURNS_WITHIN = Duration.ofMillis(1200)

/** Far longer than the grandchild lives, after which its pipes close. */
private val THREADS_END_WITHIN = Duration.ofSeconds(8)
