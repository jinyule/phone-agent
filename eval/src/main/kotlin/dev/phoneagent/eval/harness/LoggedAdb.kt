package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AdbCommand
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.oneLine
import kotlin.time.TimeSource

/**
 * [adb], each command it ran written to [writer]'s harness log once it ended: its
 * [AdbCommand.line], never its stdin, then its exit code and how long it took, or why it could not
 * run. The log is redacted as it is written; what the command printed is not logged.
 */
internal class LoggedAdb(
    private val adb: Adb,
    private val writer: RunWriter,
    private val time: TimeSource = TimeSource.Monotonic,
) : Adb {
    override fun run(command: AdbCommand): AdbOutput {
        val started = time.markNow()
        val output =
            try {
                adb.run(command)
            } catch (failed: AdbException) {
                // Logged here; the caller decides what the failure means.
                val ms = started.elapsedNow().inWholeMilliseconds
                writer.log("${command.line} -> not run in $ms ms: ${oneLine(failed.message.orEmpty())}")
                throw failed
            }
        writer.log("${command.line} -> exit ${output.exitCode} in ${started.elapsedNow().inWholeMilliseconds} ms")
        return output
    }
}
