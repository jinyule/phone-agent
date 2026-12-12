package dev.phoneagent.eval.device

import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * [adb] for one batch, until its teardown begins ([close]): from then on each command is refused, as
 * one that could not run ([AdbException]), unless the teardown runs it ([tearingDown]). So a
 * preparation or a run still going on (the shutdown hook tears the batch down from a thread of its
 * own) changes nothing on the device once it is being put back. Closing waits for the commands in
 * flight to end, so what they changed is known to the teardown before it starts.
 */
internal class GatedAdb(
    private val adb: Adb,
) : Adb {
    private val inFlight = ReentrantReadWriteLock()
    private val teardown = ThreadLocal.withInitial { false }

    @Volatile
    private var closed = false

    /** Whether the teardown has begun: no command but the teardown's runs. */
    val isClosed: Boolean get() = closed

    override fun run(command: AdbCommand): AdbOutput {
        if (teardown.get()) return adb.run(command)
        val shared = inFlight.readLock()
        shared.lock()
        try {
            if (closed) throw AdbException("${command.line} is not run: the batch is being torn down")
            return adb.run(command)
        } finally {
            shared.unlock()
        }
    }

    /**
     * Refuses every command but the teardown's from now on, and waits up to [deadline] for the
     * commands in flight to end; whether they did.
     */
    fun close(deadline: Duration): Boolean {
        closed = true
        val exclusive = inFlight.writeLock()
        if (!exclusive.tryLock(deadline.toMillis(), TimeUnit.MILLISECONDS)) return false
        exclusive.unlock()
        return true
    }

    /** Runs [work] as the teardown: the commands it runs on this thread run whether closed or not. */
    fun <T> tearingDown(work: () -> T): T {
        teardown.set(true)
        try {
            return work()
        } finally {
            teardown.set(false)
        }
    }
}
