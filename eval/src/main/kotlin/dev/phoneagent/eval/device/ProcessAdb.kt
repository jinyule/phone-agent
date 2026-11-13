package dev.phoneagent.eval.device

import dev.phoneagent.core.ExcludeFromCoverage
import java.io.IOException
import java.io.InputStream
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
 * [AdbCommand.stdin] or closed at once. A command still running after [timeout] is destroyed, and
 * fails.
 */
@ExcludeFromCoverage(reason = "spawns the host adb binary")
internal class ProcessAdb(
    private val adb: Path,
    private val serial: String,
    private val timeout: Duration,
) : Adb {
    init {
        require(Regex("[A-Za-z0-9._:-]{1,64}").matches(serial)) { "'$serial' is not a device serial" }
    }

    override fun run(command: AdbCommand): AdbOutput {
        val process = start(command)
        val stdout = drain(process.inputStream)
        val stderr = drain(process.errorStream)
        process.outputStream.use { stream -> command.stdin?.let(stream::write) }
        if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw AdbException("${command.line} did not end within $timeout")
        }
        return AdbOutput(
            process.exitValue(),
            collect(stdout, command),
            collect(stderr, command).toString(Charsets.UTF_8),
        )
    }

    private fun start(command: AdbCommand): Process =
        try {
            ProcessBuilder(listOf(adb.toString(), "-s", serial) + command.args).start()
        } catch (unstartable: IOException) {
            // No adb at that path, or not executable: no command can run, so the batch stops here.
            throw AdbException("cannot start $adb", unstartable)
        }

    private fun collect(
        output: FutureTask<ByteArray>,
        command: AdbCommand,
    ): ByteArray =
        try {
            output.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (open: TimeoutException) {
            // The process ended but something it started still holds the pipe (an adb server it forked).
            throw AdbException("${command.line} left its output open", open)
        } catch (unreadable: ExecutionException) {
            // Reading the pipe failed: what the command printed is lost, so nothing can be read from it.
            throw AdbException("cannot read the output of ${command.line}", unreadable)
        }

    private fun drain(stream: InputStream): FutureTask<ByteArray> =
        FutureTask { stream.use { it.readAllBytes() } }.also { task ->
            thread(isDaemon = true, name = "adb-output") { task.run() }
        }
}
