package dev.phoneagent.eval.device

/** Runs [AdbCommand]s on one device: [ProcessAdb] on a real one, a fake in tests. */
internal fun interface Adb {
    /**
     * Runs [command] and returns how it ended, whatever its exit code; throws [AdbException] when it
     * could not be run or did not end in time.
     */
    fun run(command: AdbCommand): AdbOutput
}

/** What a command printed, and how it exited. */
internal class AdbOutput(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: String,
) {
    /** [stdout] as UTF-8 text. */
    val text: String get() = stdout.toString(Charsets.UTF_8)
}

/** A command that could not run, failed, or printed what the harness cannot read. */
internal class AdbException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** The device is not in the state a task needs: the task is invalid and the batch stops (design §5.5). */
internal class DeviceStateException(
    message: String,
) : RuntimeException(message)

/** [command]'s output; an exit code other than 0 is an [AdbException] with what it printed on stderr. */
internal fun Adb.ok(command: AdbCommand): AdbOutput {
    val output = run(command)
    if (output.exitCode != 0) {
        throw AdbException("${command.line} exited ${output.exitCode}: ${output.stderr.trim()}")
    }
    return output
}

/** [command]'s stdout as text, after [ok]. */
internal fun Adb.text(command: AdbCommand): String = ok(command).text
