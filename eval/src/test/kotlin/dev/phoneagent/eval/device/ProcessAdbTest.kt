package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * [ProcessAdb] against fake adb programs, `/bin/sh` scripts in its place: one deadline
 * covers writing the stdin as well as the process and its outputs, a stdin fits the pipe whether the
 * program reads it or not, and the process does not outlive [ProcessAdb.run]. Each fake ends by
 * itself within seconds, so a failing test leaves nothing running for long.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ProcessAdbTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a program that reads no stdin fails at the deadline and is gone`() {
        val adb = ProcessAdb(fakeAdb("exec sleep 5").toPath(), SERIAL, Duration.ofMillis(100))
        val command = ContentWriteStdin(ByteArray(MAX_STDIN_BYTES))
        val before = children()
        val started = System.nanoTime()
        val failure = runCatching { adb.run(command) }.exceptionOrNull()
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        val left = children() - before
        left.forEach { it.onExit().get(GONE_WITHIN_S, TimeUnit.SECONDS) }
        assertEquals(
            listOf(AdbException::class.java, "${command.line} did not end within PT0.1S", true),
            listOf(failure?.javaClass, failure?.message, elapsed < WITHIN),
            "after $elapsed: $failure",
        )
    }

    @Test
    fun `the time the stdin took comes off the wait for the process`() {
        // Run reads the clock for its deadline, then for its wait on the stdin; from the next read on the
        // clock is past the deadline. Waiting for the process with a deadline of its own would see the
        // fake end by itself and return its output.
        var reads = 0
        val clock = { System.nanoTime() + if (++reads > READS_BEFORE_THE_JUMP) PAST_THE_DEADLINE.toNanos() else 0L }
        val adb = ProcessAdb(fakeAdb("exec sleep 5").toPath(), SERIAL, Duration.ofSeconds(DEADLINE_S), clock)
        val failure = runCatching { adb.run(ContentReadStatus) }.exceptionOrNull()
        assertEquals(
            listOf(AdbException::class.java, "${ContentReadStatus.line} did not end within PT${DEADLINE_S}S"),
            listOf(failure?.javaClass, failure?.message),
            "after $reads reads of the clock: $failure",
        )
        assertEquals(READS_BEFORE_THE_JUMP + 1, reads, "clock reads through the process wait")
        assertNull(failure?.cause, "the deadline ended the process wait")
    }

    @Test
    fun `a program that reads none of its stdin still takes all of it and ends`() {
        val adb = ProcessAdb(fakeAdb("sleep 1; exit 3").toPath(), SERIAL, Duration.ofSeconds(10))
        val output = adb.run(ContentWriteStdin(ByteArray(MAX_STDIN_BYTES)))
        assertEquals(listOf(3, 0, ""), listOf(output.exitCode, output.stdout.size, output.stderr))
    }

    @Test
    fun `a program that reads its stdin gives it back whole`() {
        val adb = ProcessAdb(fakeAdb("exec cat").toPath(), SERIAL, Duration.ofSeconds(10))
        val input = ByteArray(MAX_STDIN_BYTES) { (it % 251).toByte() }
        val output = adb.run(ContentWriteStdin(input))
        assertEquals(listOf(0, ""), listOf(output.exitCode, output.stderr))
        assertArrayEquals(input, output.stdout)
    }

    @Test
    fun `the exit code and stderr come back`() {
        val adb = ProcessAdb(fakeAdb("echo oops >&2; exit 2").toPath(), SERIAL, Duration.ofSeconds(10))
        val output = adb.run(ContentReadStatus)
        assertEquals(listOf(2, 0, "oops\n"), listOf(output.exitCode, output.stdout.size, output.stderr))
    }

    @Test
    fun `a timeout that is not positive or too long fails before adb starts`() {
        val marker = File(dir, "started")
        val adb = fakeAdb("touch '$marker'; exec sleep 1").toPath()
        val timeouts = listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofSeconds(Long.MAX_VALUE))
        val failures =
            timeouts.map { timeout ->
                runCatching { ProcessAdb(adb, SERIAL, timeout).run(ContentReadStatus) }.exceptionOrNull()?.javaClass
            }
        assertEquals(
            List(timeouts.size) { IllegalArgumentException::class.java } + false,
            failures + appears(marker, Duration.ofSeconds(1)),
        )
    }

    /** Whether [file] is there within [wait]: a fake that started makes its marker within milliseconds. */
    private fun appears(
        file: File,
        wait: Duration,
    ): Boolean {
        val end = System.nanoTime() + wait.toNanos()
        while (!file.exists() && System.nanoTime() < end) Thread.sleep(POLL_MS)
        return file.exists()
    }

    /** A fake adb in [dir] that runs [body] with `/bin/sh`, whatever its arguments. */
    private fun fakeAdb(body: String): File {
        assumeTrue(File("/bin/sh").canExecute(), "no /bin/sh to run a fake adb with")
        return File(dir, "adb").apply {
            writeText("#!/bin/sh\n$body\n")
            check(setExecutable(true)) { "cannot make $this executable" }
        }
    }

    private fun children(): Set<ProcessHandle> =
        ProcessHandle
            .current()
            .children()
            .toList()
            .toSet()
}

private const val SERIAL = "emulator-5554"
private const val GONE_WITHIN_S = 2L
private const val POLL_MS = 20L

/** Far below the fake's five seconds, and loose enough for a loaded machine. */
private val WITHIN = Duration.ofSeconds(2)

/** Far past the fake's five seconds: only a run that waits for the process as a whole meets it. */
private const val DEADLINE_S = 30L

/** The reads of the clock that tell the time as it is: the deadline, then the wait on the stdin. */
private const val READS_BEFORE_THE_JUMP = 2

/** How far the clock jumps: past a deadline of [DEADLINE_S] taken at the first read. */
private val PAST_THE_DEADLINE = Duration.ofSeconds(DEADLINE_S + 1)
