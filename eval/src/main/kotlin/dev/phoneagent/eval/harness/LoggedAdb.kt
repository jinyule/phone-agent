package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Adb
import dev.phoneagent.eval.device.AdbCommand
import dev.phoneagent.eval.device.AdbException
import dev.phoneagent.eval.device.AdbOutput
import dev.phoneagent.eval.device.oneLine
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TimeSource

/**
 * [adb], each command it ran written to [writer]'s harness log once it ended: its
 * [AdbCommand.line], never its stdin, then its exit code and how long it took, or why it could not
 * run. The log is redacted as it is written; what the command printed is not logged. A line the log
 * cannot take does not fail the command, so a teardown is not cut short by its log: the lines missed
 * are counted, and the first failure kept ([unlogged]), for the batch to report at its end.
 */
internal class LoggedAdb(
    private val adb: Adb,
    private val writer: RunWriter,
    private val time: TimeSource = TimeSource.Monotonic,
) : Adb {
    private val missed = AtomicInteger()

    @Volatile
    private var firstMissed: String? = null

    /** The lines the log could not take, and why the first could not; `null` when it took them all. */
    val unlogged: String?
        get() = firstMissed?.let { "the harness log missed ${missed.get()} adb lines, the first as $it" }

    override fun run(command: AdbCommand): AdbOutput {
        val started = time.markNow()
        val output =
            try {
                adb.run(command)
            } catch (failed: AdbException) {
                // Logged here; the caller decides what the failure means.
                val ms = started.elapsedNow().inWholeMilliseconds
                log("${command.line} -> not run in $ms ms: ${oneLine(failed.message.orEmpty())}")
                throw failed
            }
        log("${command.line} -> exit ${output.exitCode} in ${started.elapsedNow().inWholeMilliseconds} ms")
        return output
    }

    private fun log(line: String) {
        try {
            writer.log(line)
        } catch (missedLine: HarnessException) {
            // The command ran all the same; the batch reports the log's failure once it has ended.
            if (missed.getAndIncrement() == 0) firstMissed = oneLine(missedLine.message.orEmpty())
        }
    }
}
