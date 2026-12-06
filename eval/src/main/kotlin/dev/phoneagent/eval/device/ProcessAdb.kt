package dev.phoneagent.eval.device

import dev.phoneagent.core.ExcludeFromCoverage
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/**
 * [Adb] through the host's adb binary [adb], at the device [serial]. Each command is one process
 * started from an argument list, with no host shell in between; its stdin is the command's
 * [AdbCommand.stdin] or closed at once. One deadline, [timeout] after [run] is called, covers starting
 * the process, writing the stdin, the process ending and reading both of its outputs: whatever is not
 * done by then fails with [AdbException], as does a write or a read that fails. The time starting
 * takes comes off the deadline, but `ProcessBuilder.start` itself returns when it is done, so the
 * deadline cannot cut a start short: after a start past it, what is done already is still taken,
 * and the rest fails at once. The process is destroyed before [run] returns or throws; on success it
 * has ended already. A [timeout] that is not
 * positive, or too long for a [Long] of nanoseconds, fails here with [IllegalArgumentException],
 * before any command starts. [nanoTime] tells the time for the deadline, [System.nanoTime] unless a
 * test gives its own clock.
 *
 * Only the process is destroyed, not what it started: an adb server it forks must live on. Such a
 * descendant keeps the pipes it inherited; destroying the process closes this end of them. A thread
 * already blocked reading the stdout or the stderr is not stopped by that: on Linux the close may
 * leave its read going on, until the descendant writes, closes its end or ends; on macOS the close may
 * wake the read. Either way the thread may still run when [run] returns. A stdin has at most
 * [MAX_STDIN_BYTES], so it goes into its pipe in one write, and neither the write nor destroying the
 * process waits for a reader, unless macOS's pipe memory is used up (`kern.ipc.maxpipekva`): then a
 * stdin of more than 512 bytes waits until a reader takes the data in or the last read end is closed
 * ([MAX_STDIN_BYTES]). A descendant of adb that inherited the read end keeps it open after adb ends,
 * so cleaning up the stdin may run past the deadline.
 */
@ExcludeFromCoverage(reason = "spawns the host adb binary")
internal class ProcessAdb(
    private val adb: Path,
    private val serial: String,
    private val timeout: Duration,
    private val nanoTime: () -> Long = System::nanoTime,
) : Adb {
    init {
        require(Regex("[A-Za-z0-9._:-]{1,64}").matches(serial)) { "'$serial' is not a device serial" }
        require(timeout > Duration.ZERO) { "a timeout of $timeout is not positive" }
    }

    private val timeoutNanos: Long =
        try {
            timeout.toNanos()
        } catch (tooLong: ArithmeticException) {
            // More nanoseconds than a Long holds, about 292 years: no deadline can be counted that far.
            throw IllegalArgumentException("a timeout of $timeout is too long", tooLong)
        }

    override fun run(command: AdbCommand): AdbOutput {
        // The sum may wrap, as nanoTime may: only differences with it are read ([remaining]).
        val deadline = nanoTime() + timeoutNanos
        val process = start(command)
        try {
            return finish(process, command, deadline)
        } finally {
            process.destroyForcibly()
        }
    }

    private fun start(command: AdbCommand): Process =
        try {
            ProcessBuilder(listOf(adb.toString(), "-s", serial) + command.args).start()
        } catch (unstartable: IOException) {
            // No adb at that path, or not executable: no command can run, so the batch stops here.
            throw AdbException("cannot start $adb", unstartable)
        }

    /** The output of [process] once it took its input and ended, all by [deadline] ([nanoTime]). */
    private fun finish(
        process: Process,
        command: AdbCommand,
        deadline: Long,
    ): AdbOutput {
        val stdout = background { process.inputStream.use { it.readAllBytes() } }
        val stderr = background { process.errorStream.use { it.readAllBytes() } }
        val stdin = background { process.outputStream.use { stream -> command.stdin?.let(stream::write) } }
        val late = "${command.line} did not end within $timeout"
        await(stdin, deadline, late, "cannot write the input of ${command.line}")
        if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS)) throw AdbException(late)
        // Ended, but something it started may still hold a pipe (an adb server it forked).
        val open = "${command.line} left its output open"
        val unreadable = "cannot read the output of ${command.line}"
        return AdbOutput(
            process.exitValue(),
            await(stdout, deadline, open, unreadable),
            await(stderr, deadline, open, unreadable).toString(Charsets.UTF_8),
        )
    }

    /** What [task] gives by [deadline]; [AdbException] with [late] when it is not done, [failed] when it threw. */
    private fun <T> await(
        task: FutureTask<T>,
        deadline: Long,
        late: String,
        failed: String,
    ): T =
        try {
            task.get(remaining(deadline), TimeUnit.NANOSECONDS)
        } catch (notDone: TimeoutException) {
            // The deadline passed first: run destroys the process, which closes this end of its pipes. A thread
            // still reading an output may go on after that, and closing the stdin may wait (both in the class).
            throw AdbException(late, notDone)
        } catch (broken: ExecutionException) {
            // The pipe failed (the process ended before it read its input, say): the command did not run whole.
            throw AdbException(failed, broken)
        }

    private fun remaining(deadline: Long): Long = maxOf(0, deadline - nanoTime())

    private fun <T> background(work: () -> T): FutureTask<T> =
        FutureTask<T> { work() }.also { task -> thread(isDaemon = true, name = "adb-pipe") { task.run() } }
}
