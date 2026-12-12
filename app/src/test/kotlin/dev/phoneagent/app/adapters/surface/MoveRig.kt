package dev.phoneagent.app.adapters.surface

import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.SurfaceCapability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A [HelperSurfaces] on real threads whose helper calls can be held: [gate] holds the first call
 * equal to its text until it is answered. [seen] lists the helper's calls, safe to read while
 * helper calls run on other threads.
 */
internal class MoveRig(
    maxDisplays: Int,
) {
    private val pool = Executors.newFixedThreadPool(IO_THREADS)
    val io = pool.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + io)
    val source = FakeSource()
    val helper = FakeHelperCore()
    val seen = CopyOnWriteArrayList<String>()
    private val gates = CopyOnWriteArrayList<Gate>()
    val surfaces = HelperSurfaces(source, FakeDevice(), scope, SurfaceConfig(maxDisplays = maxDisplays), io)

    /** Holds the first helper call equal to [call] until [answer]. */
    class Gate(
        private val call: String,
    ) {
        private val entered = CountDownLatch(1)
        private val answered = CountDownLatch(1)

        fun on(call: String) {
            if (call == this.call && entered.count == 1L) {
                entered.countDown()
                answered.await(LATCH_S, TimeUnit.SECONDS)
            }
        }

        fun awaitEntry() {
            assertTrue("the helper call $call was made", entered.await(LATCH_S, TimeUnit.SECONDS))
        }

        fun answer() = answered.countDown()
    }

    fun gate(call: String): Gate = Gate(call).also { gates += it }

    /** The task's display with Android task [androidTask] on top of it. */
    suspend fun displayFor(
        task: TaskId,
        androidTask: Int,
    ): HeldDisplay {
        surfaces.ready(task)
        return checkNotNull(surfaces.displayOf(task)).also { helper.top[it.displayId] = androidTask }
    }

    fun count(call: String): Int = seen.count { it == call }

    /** Whether the task lease is free now; taken, it is given back at once. */
    fun leaseFree(task: TaskId): Boolean {
        val lease = surfaces.taskLease(task)
        return lease.take().also { if (it) lease.give() }
    }

    /** The disconnect is followed: the displays are marked gone under the lock. */
    suspend fun disconnect() {
        source.connect(null)
        assertNotNull(
            "the disconnect is followed",
            withTimeoutOrNull(CALL_MS) { surfaces.capability.first { it is SurfaceCapability.Unavailable } },
        )
    }

    companion object {
        const val IO_THREADS = 4
        const val CALL_MS = 3_000L
        const val SETUP_MS = 10_000L
        const val LATCH_S = 15L
        const val POLL_MS = 10L
        const val TEST_MS = 60_000L

        /** Runs [check] on a rig whose helper is connected and probed; every gate is answered at the end. */
        fun rig(
            maxDisplays: Int,
            check: suspend (MoveRig) -> Unit,
        ) = runBlocking {
            val rig = MoveRig(maxDisplays)
            try {
                rig.helper.onCall = { call ->
                    rig.seen += call
                    rig.gates.forEach { it.on(call) }
                }
                rig.source.connect(rig.helper)
                val probed =
                    withTimeoutOrNull(SETUP_MS) { rig.surfaces.capability.first { it is SurfaceCapability.Available } }
                assertNotNull("the helper is probed", probed)
                check(rig)
            } finally {
                rig.gates.forEach { it.answer() }
                try {
                    withTimeout(CALL_MS) {
                        rig.scope.coroutineContext.job
                            .cancelAndJoin()
                    }
                } finally {
                    rig.io.close()
                }
            }
        }
    }
}

/** [call]'s result, or the [IOException] it failed with. */
internal suspend fun outcome(call: suspend () -> Any?): Any? =
    try {
        call()
    } catch (failure: IOException) {
        failure
    }

/** Waits up to [MoveRig.CALL_MS] for [what]; whether it held by then. */
internal suspend fun eventually(what: () -> Boolean): Boolean =
    withTimeoutOrNull(MoveRig.CALL_MS) {
        while (!what()) delay(MoveRig.POLL_MS)
        true
    } ?: false
