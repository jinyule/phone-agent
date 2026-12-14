package dev.phoneagent.eval.harness

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A batch's teardown ([work], which returns its problems), run once by whoever asks first: the batch
 * once it ends ([run]), or the JVM's shutdown hook when the JVM exits before that ([onShutdown]).
 * [work] runs adb commands only, nothing that needs the batch's coroutines, files or network, so the
 * hook can run it while the batch's thread is still somewhere else.
 */
internal class OnceTeardown(
    private val work: () -> List<String>,
) {
    private val claimed = AtomicBoolean(false)
    private val ended = CountDownLatch(1)

    /** Runs the teardown and returns its problems, or `null` when it was claimed already. */
    fun run(): List<String>? {
        if (!claimed.compareAndSet(false, true)) return null
        try {
            return work()
        } finally {
            ended.countDown()
        }
    }

    /**
     * The shutdown hook's part: runs the teardown on a thread of its own unless it was claimed
     * already, and waits up to [deadline] for whichever run claimed it to end, so a teardown the batch
     * began is waited for, not run again, and one that hangs does not keep the JVM from exiting.
     * Returns whether it ended in time.
     */
    fun onShutdown(deadline: Duration): Boolean {
        thread(name = "eval-teardown", isDaemon = true) { run() }
        return ended.await(deadline.toMillis(), TimeUnit.MILLISECONDS)
    }
}
