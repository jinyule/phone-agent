package dev.phoneagent.eval.harness

import dev.phoneagent.eval.device.Forward
import dev.phoneagent.eval.device.ForwardList
import dev.phoneagent.eval.device.PidofHelper
import dev.phoneagent.eval.device.ReverseRemove
import dev.phoneagent.eval.device.line
import dev.phoneagent.eval.device.out
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The shutdown hook's teardown of a batch whose command in flight outlasts the teardown's deadline. */
@Timeout(60)
internal class LiveRunHookTest : LiveRunBench() {
    @Test
    fun `the hook waits for the command in flight and the teardown within one deadline, and outwaited is a problem`() {
        ready(runs = 0)
        teardownDeadline = Duration.ofMillis(DEADLINE_MS)
        var forwarded = false
        adb.state(line(ForwardList)) { out(if (forwarded) "$SERIAL tcp:$PORT tcp:$PORT\n" else "") }
        adb.effect(line(ReverseRemove(GATEWAY))) { Thread.sleep(SLOW_TEARDOWN_MS) }
        val tornDown = CountDownLatch(1)
        adb.effect(line(PidofHelper)) { tornDown.countDown() }
        val hookEnded = CountDownLatch(1)
        var hookMs: Long? = null
        adb.effect(line(Forward(PORT))) {
            forwarded = true
            thread {
                val began = System.nanoTime()
                hooksAdded.single().invoke()
                hookMs = (System.nanoTime() - began) / NANOS_PER_MS
                hookEnded.countDown()
            }
            hookEnded.await(WAIT_S, TimeUnit.SECONDS)
        }
        val end = run(BOTH.take(1))
        assertTrue(tornDown.await(WAIT_S, TimeUnit.SECONDS), "the hook's teardown did not end")
        val took = checkNotNull(hookMs)
        assertTrue(took < DEADLINE_MS * 3 / 2, "the hook took $took ms, not one deadline of $DEADLINE_MS ms")
        val stillRunning = "a device step was still running when the teardown began, which ran beside it"
        val byTheHook = "the JVM's shutdown hook ran the teardown, whose problems are not known here"
        assertEquals(listOf(stillRunning, byTheHook), end.teardown)
    }

    @Test
    fun `a quick teardown ends before the hook returns, though the command in flight outlasts the deadline`() {
        ready(runs = 0)
        teardownDeadline = Duration.ofMillis(DEADLINE_MS)
        var forwarded = false
        adb.state(line(ForwardList)) { out(if (forwarded) "$SERIAL tcp:$PORT tcp:$PORT\n" else "") }
        val tornDown = CountDownLatch(1)
        adb.effect(line(PidofHelper)) { tornDown.countDown() }
        val hookEnded = CountDownLatch(1)
        var endedInTime: Boolean? = null
        adb.effect(line(Forward(PORT))) {
            forwarded = true
            thread {
                hooksAdded.single().invoke()
                endedInTime = tornDown.count == 0L
                hookEnded.countDown()
            }
            hookEnded.await(WAIT_S, TimeUnit.SECONDS)
        }
        run(BOTH.take(1))
        assertTrue(tornDown.await(WAIT_S, TimeUnit.SECONDS), "the hook's teardown did not end")
        assertEquals(true, endedInTime, "the teardown had ended when the hook returned")
    }

    private companion object {
        const val DEADLINE_MS = 2_000L
        const val SLOW_TEARDOWN_MS = 5_000L
        const val NANOS_PER_MS = 1_000_000L
        const val WAIT_S = 30L
    }
}
