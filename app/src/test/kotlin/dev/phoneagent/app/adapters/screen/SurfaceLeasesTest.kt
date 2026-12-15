package dev.phoneagent.app.adapters.screen

import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.Frame
import dev.phoneagent.core.ports.LaunchTarget
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The leases on the device's displays ([SurfaceLeases]) and the port that calls under them
 * ([LeasedScreen]): one call holds a display at a time, a call in another display does not count,
 * and a call gives its display back however it ends.
 */
class SurfaceLeasesTest {
    private val leases = SurfaceLeases()

    /**
     * A port on display [display] whose awaitChange runs [wait]; an act is listed in [planned], with
     * the screens it was planned and allowed on, and fails; a stale question is listed there too and
     * answered MOVED; its other calls are not used.
     */
    private class Port(
        display: Int,
        private val wait: suspend () -> Boolean,
    ) : ScreenPort {
        override val surface = SurfaceRef(display, SurfaceKind.MAIN)
        var calls = 0
        val planned = ArrayList<Pair<SnapshotId?, SnapshotId?>>()

        override suspend fun snapshot(options: SnapshotOptions): ScreenSnapshot = error("not used")

        override suspend fun act(
            action: UiAction,
            on: SnapshotId?,
            judged: SnapshotId?,
            check: ActionCheck,
        ): ActionOutcome {
            planned += on to judged
            throw ScreenUnavailableException("acted")
        }

        override suspend fun staleBeforeCheck(
            action: UiAction,
            on: SnapshotId?,
            judged: SnapshotId?,
        ): ActionOutcome.StaleReason {
            planned += on to judged
            return ActionOutcome.StaleReason.MOVED
        }

        override suspend fun launch(target: LaunchTarget): ActionOutcome = error("not used")

        override suspend fun frame(
            maxEdge: Int,
            som: Boolean,
        ): Frame? = error("not used")

        override suspend fun awaitChange(timeoutMs: Long): Boolean {
            calls++
            return wait()
        }
    }

    /** Why [call] was refused, `null` when it was not. */
    private suspend fun refusal(call: suspend () -> Boolean): String? =
        try {
            call()
            null
        } catch (unavailable: ScreenUnavailableException) {
            unavailable.message
        }

    @Test
    fun aDisplayHeldIsRefusedUntilItIsGivenBackAndOtherDisplaysAreLeasedApart() {
        assertTrue(leases.take(0))
        assertFalse(leases.take(0))
        assertTrue("another display", leases.take(1))
        leases.give(0)
        assertTrue(leases.take(0))
    }

    @Test
    fun aCallWhileAnotherPortsCallIsInTheDisplayIsRefusedWithoutReachingItsPort() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val first =
                Port(0) {
                    release.await()
                    true
                }
            val second = Port(0) { true }
            val other = Port(1) { true }
            val holding = launch(start = CoroutineStart.UNDISPATCHED) { LeasedScreen(first, leases).awaitChange(1) }
            assertEquals("display 0 is in use by another call", refusal { LeasedScreen(second, leases).awaitChange(1) })
            assertEquals(
                "the refused call left the holder's lease held",
                "display 0 is in use by another call",
                refusal { LeasedScreen(second, leases).awaitChange(1) },
            )
            assertEquals("the refused calls did not reach their port", 0, second.calls)
            assertTrue("another display is free", LeasedScreen(other, leases).awaitChange(1))

            release.complete(Unit)
            holding.join()
            assertTrue("given back once it returned", LeasedScreen(second, leases).awaitChange(1))
        }

    @Test
    fun anActionGoesToThePortWithTheScreensItWasPlannedAndAllowedOn() =
        runTest {
            val port = Port(0) { true }
            val tap = UiAction.Tap(Target.Point(500, 500))
            val leased = LeasedScreen(port, leases)
            val refused = refusal { leased.act(tap, SnapshotId("s1"), SnapshotId("s2")).let { true } }

            assertEquals("acted", refused)
            assertEquals(listOf(SnapshotId("s1") to SnapshotId("s2")), port.planned)
        }

    @Test
    fun aStaleQuestionGoesToThePortUnderTheLeaseAndIsRefusedWhileAnotherCallHoldsTheDisplay() =
        runTest {
            val port = Port(0) { true }
            val tap = UiAction.Tap(Target.Point(500, 500))
            val leased = LeasedScreen(port, leases)
            val answer = leased.staleBeforeCheck(tap, SnapshotId("s1"), SnapshotId("s2"))
            assertTrue("given back once it answered", LeasedScreen(port, leases).awaitChange(1))

            val release = CompletableDeferred<Unit>()
            val first =
                Port(0) {
                    release.await()
                    true
                }
            val holding = launch(start = CoroutineStart.UNDISPATCHED) { LeasedScreen(first, leases).awaitChange(1) }
            val refused = refusal { leased.staleBeforeCheck(tap, SnapshotId("s3"), null).let { true } }
            release.complete(Unit)
            holding.join()

            assertEquals(ActionOutcome.StaleReason.MOVED, answer)
            assertEquals("display 0 is in use by another call", refused)
            assertEquals(listOf(SnapshotId("s1") to SnapshotId("s2")), port.planned)
        }

    @Test
    fun aCallThatFailsGivesItsDisplayBack() =
        runTest {
            val failing = Port(0) { throw ScreenUnavailableException("gone") }
            val screen = LeasedScreen(failing, leases)
            assertEquals("gone", refusal { screen.awaitChange(1) })
            assertEquals("gone", refusal { screen.awaitChange(1) })
            assertEquals("both calls reached the port", 2, failing.calls)
        }

    @Test
    fun aCallCancelledInTheDisplayGivesItBack() =
        runTest {
            val hanging = Port(0) { CompletableDeferred<Boolean>().await() }
            val screen = LeasedScreen(hanging, leases)
            val call = launch(start = CoroutineStart.UNDISPATCHED) { screen.awaitChange(1) }
            call.cancel()
            call.join()
            assertTrue(leases.take(0))
        }

    @Test(timeout = 60_000)
    fun onRealThreadsOneCallerAtATimeHoldsADisplay() {
        repeat(ROUNDS) { round ->
            val leases = SurfaceLeases()
            val holders = AtomicInteger(0)
            val highest = AtomicInteger(0)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(THREADS)
            try {
                val runs =
                    List(THREADS) {
                        pool.submit {
                            start.await()
                            repeat(TAKES) {
                                if (leases.take(0)) {
                                    highest.accumulateAndGet(holders.incrementAndGet()) { a, b -> maxOf(a, b) }
                                    Thread.yield()
                                    holders.decrementAndGet()
                                    leases.give(0)
                                }
                            }
                        }
                    }
                start.countDown()
                runs.forEach { it.get(WAIT_S, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            assertEquals("round $round", 1, highest.get())
        }
    }

    private companion object {
        const val ROUNDS = 100
        const val THREADS = 4
        const val TAKES = 500
        const val WAIT_S = 20L
    }
}
