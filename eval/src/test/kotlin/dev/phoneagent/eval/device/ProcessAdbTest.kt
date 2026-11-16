package dev.phoneagent.eval.device

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * [ProcessAdb] against fake adb programs, `/bin/sh` scripts in its place (fix-list F15): one deadline
 * covers writing the stdin as well as the process and its outputs, a failed write is an
 * [AdbException], and the process does not outlive [ProcessAdb.run]. Each fake ends by itself within
 * seconds, so a failing test leaves nothing running for long.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ProcessAdbTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `a program that reads no stdin fails at the deadline and is gone`() {
        val adb = ProcessAdb(fakeAdb("exec sleep 5").toPath(), SERIAL, Duration.ofMillis(100))
        val command = ContentWriteStdin(ByteArray(MIB))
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
    fun `a write that fails is an AdbException`() {
        val adb = ProcessAdb(fakeAdb("exit 3").toPath(), SERIAL, Duration.ofSeconds(10))
        val command = ContentWriteStdin(ByteArray(MIB))
        val failure = runCatching { adb.run(command) }.exceptionOrNull()
        assertEquals(
            listOf(AdbException::class.java, "cannot write the input of ${command.line}", true),
            listOf(
                failure?.javaClass,
                failure?.message,
                generateSequence(failure?.cause) { it.cause }.any { it is IOException },
            ),
            "$failure",
        )
    }

    @Test
    fun `a program that reads its stdin gives it back whole`() {
        val adb = ProcessAdb(fakeAdb("exec cat").toPath(), SERIAL, Duration.ofSeconds(10))
        val input = ByteArray(MIB) { (it % 251).toByte() }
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
private const val MIB = 1 shl 20
private const val GONE_WITHIN_S = 2L

/** Far below the fake's five seconds, and loose enough for a loaded machine. */
private val WITHIN = Duration.ofSeconds(2)
