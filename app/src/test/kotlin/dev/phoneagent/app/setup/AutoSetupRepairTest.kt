package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.app.helper.SelfGrant
import dev.phoneagent.privileged.GrantResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [AutoSetup]'s repair of our accessibility service when the system does not bind it (design
 * §4.3): when one runs, one at a time, and where it stands; over fakes, in virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AutoSetupRepairTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val helper = FakeHelperPort()
    private var agreed = true
    private var held = false

    /** The service as bound; turning it on does not bind it, as when it is stuck. */
    private val service = MutableStateFlow<Any?>(null)
    private var switched = 0
    private var switching = SwitchResult.ON

    /** The helper's state and the permission, read through holds the test may arm. */
    private val stateRead = Hold()
    private val heldCheck = Hold()

    /** The repairs kept, read through a hold the test may arm. */
    private val budgetRead = Hold()

    /** Runs on each read of the helper's state, after [stateRead]. */
    private var onStateRead: () -> Unit = {}

    /** What a repair comes to; each counts in [repairs]. */
    private var repairing: suspend () -> RepairResult = { RepairResult.REPAIRED }
    private var repairs = 0
    private var unlocked = true

    /** The repairs kept across processes, on a clock the test moves ([now]). */
    private val log = MemoryRepairLog()
    private var now = 1_000_000L
    private var budget: RepairBudget = noRepairLimit()

    private fun TestScope.autoSetup(): AutoSetup = autoSetup(backgroundScope)

    /**
     * Over the fakes, the service watched as [watch] shows it; a helper asked grants, and the app
     * holds the permission from then on.
     */
    private fun autoSetup(
        scope: CoroutineScope,
        watch: StateFlow<Any?> = service,
    ): AutoSetup =
        AutoSetup(
            note =
                object : AgreementNote {
                    override fun read(): Boolean = agreed

                    override fun write(agreed: Boolean): Boolean {
                        this@AutoSetupRepairTest.agreed = agreed
                        return true
                    }
                },
            helper =
                lazyOf(
                    object : HelperLauncher.Helper by helper {
                        override val state: HelperState
                            get() {
                                stateRead.pass()
                                onStateRead()
                                return helper.state
                            }
                    },
                ),
            held = {
                heldCheck.pass()
                held
            },
            grantOf = {
                SelfGrant {
                    held = true
                    GrantResult.GRANTED
                }
            },
            switch = {
                switched++
                switching
            },
            repair = {
                repairs++
                repairing()
            },
            unlocked = { unlocked },
            budget = budget,
            probeScreens = {},
            launches = quietLaunches(),
            service = watch,
            connectTimeoutMs = CONNECT_MS,
            scope = scope,
        )

    @Test
    fun `a service not bound in time is repaired, and the repair is where it stands`() =
        runTest {
            helper.set(FakeHelperPort.connected(PID))
            val auto = autoSetup()
            auto.start()
            runCurrent()
            assertEquals(0, repairs)
            advanceTimeBy(CONNECT_MS + 1)
            runCurrent()
            assertEquals(1, repairs)
            val now = auto.state.value
            assertEquals(SwitchStage.NOT_BOUND to RepairStage.REPAIRED, now.accessibility to now.repair)
        }

    @Test
    fun `a service bound once the wait for it is up, before its repair starts, is not repaired`() =
        runTest {
            helper.set(FakeHelperPort.connected(PID))
            budget = RepairBudget(log, { now }, limit = 1, windowMs = WINDOW_MS)
            val auto = autoSetup()
            auto.start()
            runCurrent()
            advanceTimeBy(CONNECT_MS)
            // The wait is up; the system binds it as turning on records that it did not: before
            // the repair that follows takes its lock.
            onStateRead = { service.value = Any() }
            runCurrent()
            assertEquals("no repair, no budget taken", listOf(0, 0), listOf(repairs, log.read().size))
            assertEquals(null, auto.state.value.repair)
        }

    @Test
    fun `a repair needs the agreement, the permission and an unlocked phone`() =
        runTest {
            val rows =
                listOf(
                    Triple("all", Triple(true, true, true), 1),
                    Triple("not agreed", Triple(false, true, true), 0),
                    Triple("not held", Triple(true, false, true), 0),
                    Triple("locked", Triple(true, true, false), 0),
                ).map { (label, given, want) ->
                    agreed = given.first
                    held = given.second
                    unlocked = given.third
                    val before = repairs
                    autoSetup().repairStuck()
                    runCurrent()
                    Triple(label, repairs - before, want)
                }
            assertRows(rows)
        }

    @Test
    fun `one repair at a time, and neither it nor turning on while the other is under way`() =
        runTest {
            held = true
            val done = CompletableDeferred<RepairResult>()
            repairing = { done.await() }
            val auto = autoSetup()
            auto.repairStuck()
            auto.repairStuck()
            runCurrent()
            assertEquals(1 to RepairStage.REPAIRING, repairs to auto.state.value.repair)
            // Turning it on would write the list the repair is writing.
            auto.reopen()
            runCurrent()
            assertEquals(0, switched)
            done.complete(RepairResult.REPAIRED)
            runCurrent()
            assertEquals(RepairStage.REPAIRED, auto.state.value.repair)
            auto.reopen()
            runCurrent()
            auto.repairStuck()
            runCurrent()
            assertEquals(Triple(1, 1, SwitchStage.SWITCHING), Triple(switched, repairs, auto.state.value.accessibility))
        }

    @Test
    fun `after a repair got stuck or was refused, none runs again until the service is bound`() =
        runTest {
            held = true
            val rows =
                listOf(RepairResult.STUCK, RepairResult.REFUSED).flatMap { result ->
                    service.value = null
                    repairing = { result }
                    val auto = autoSetup()
                    auto.start()
                    val before = repairs
                    auto.repairStuck()
                    runCurrent()
                    auto.repairStuck()
                    runCurrent()
                    val gaveUp = repairs - before
                    service.value = Any()
                    runCurrent()
                    val bound = auto.state.value.repair
                    service.value = null
                    auto.repairStuck()
                    runCurrent()
                    listOf(
                        Triple("$result, tried", gaveUp, 1),
                        Triple("$result, once bound", bound, null),
                        Triple("$result, tried after", repairs - before, 2),
                    )
                }
            assertRows(rows)
        }

    @Test
    fun `each way a repair ends is where it stands, also one that throws`() =
        runTest {
            held = true
            val rows =
                RepairResult.entries.map { result ->
                    repairing = { result }
                    val auto = autoSetup()
                    auto.repairStuck()
                    runCurrent()
                    Triple(
                        "$result",
                        auto.state.value.repair
                            ?.name,
                        result.name,
                    )
                }
            assertRows(rows)
            repairing = { throw IllegalStateException("the settings provider went away") }
            val failures = mutableListOf<Throwable>()
            val handler = CoroutineExceptionHandler { _, failed -> failures += failed }
            val auto =
                autoSetup(scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler))
            auto.repairStuck()
            runCurrent()
            assertEquals(RepairStage.STUCK, auto.state.value.repair)
            assertEquals(listOf(IllegalStateException::class.java), failures.map { it.javaClass })
        }

    @Test
    fun `repairs that heal and break again stop once the budget is spent, until the window lets one again`() =
        runTest {
            held = true
            budget = RepairBudget(log, { now }, limit = 3, windowMs = WINDOW_MS)
            val auto = autoSetup()
            auto.start()
            val stages =
                (1..4).map {
                    // Repaired, bound, and stuck again a minute later.
                    auto.repairStuck()
                    runCurrent()
                    val stage = auto.state.value.repair
                    service.value = Any()
                    runCurrent()
                    service.value = null
                    now += MINUTE_MS
                    stage
                }
            val spent = repairs
            // Bound again, then stuck again: still spent within the window.
            auto.repairStuck()
            runCurrent()
            val stillSpent = repairs to auto.state.value.repair
            // The first of the three falls out of the window: one more may start.
            now = 1_000_000L + WINDOW_MS
            service.value = Any()
            runCurrent()
            service.value = null
            auto.repairStuck()
            runCurrent()
            assertRows(
                listOf(
                    Triple("stages", stages, List(3) { RepairStage.REPAIRED } + RepairStage.KEEPS_STOPPING),
                    Triple("repairs", spent, 3),
                    Triple("once bound, stuck again", stillSpent, 3 to RepairStage.KEEPS_STOPPING),
                    Triple("after the window", repairs to auto.state.value.repair, 4 to RepairStage.REPAIRED),
                ),
            )
        }

    @Test
    fun `once the budget is spent, none starts until the service is bound again, also when the window lets one`() =
        runTest {
            held = true
            budget = RepairBudget(log, { now }, limit = 1, windowMs = WINDOW_MS)
            val auto = autoSetup()
            auto.start()
            auto.repairStuck()
            runCurrent()
            auto.repairStuck()
            runCurrent()
            val spent = repairs to auto.state.value.repair
            now += WINDOW_MS
            auto.repairStuck()
            runCurrent()
            val notBound = repairs to auto.state.value.repair
            service.value = Any()
            runCurrent()
            val bound = auto.state.value.repair
            service.value = null
            auto.repairStuck()
            runCurrent()
            assertRows(
                listOf(
                    Triple("spent", spent, 1 to RepairStage.KEEPS_STOPPING),
                    Triple("window passed, not bound", notBound, 1 to RepairStage.KEEPS_STOPPING),
                    Triple("bound", bound, null),
                    Triple("stuck again", repairs to auto.state.value.repair, 2 to RepairStage.REPAIRED),
                ),
            )
        }

    @Test
    fun `the repairs of earlier processes count, those kept later than the time since boot do not`() =
        runTest {
            held = true
            budget = RepairBudget(log, { now }, limit = 2, windowMs = WINDOW_MS)
            log.times = listOf(now - 2 * MINUTE_MS, now - MINUTE_MS)
            val spent = autoSetup()
            spent.repairStuck()
            runCurrent()
            val earlier = repairs to spent.state.value.repair
            // Kept ahead of the clock: from before the phone restarted, when the clock began anew; ones it
            // has reached count (RepairBudgetTest).
            log.times = listOf(now + MINUTE_MS, now + 2 * MINUTE_MS)
            val restarted = autoSetup()
            restarted.repairStuck()
            runCurrent()
            assertRows(
                listOf(
                    Triple("earlier processes", earlier, 0 to RepairStage.KEEPS_STOPPING),
                    Triple("before a restart", repairs to restarted.state.value.repair, 1 to RepairStage.REPAIRED),
                    Triple("kept", log.times, listOf(now)),
                ),
            )
        }

    @Test
    fun `a bind as a repair ends, before it is stuck, clears it, and the next crash is repaired`() =
        runTest {
            assertEquals(null to 2, boundAsTheRepairEnds(beforeTheWrite = true))
        }

    @Test
    fun `a bind just after a repair is stuck clears it, and the next crash is repaired`() =
        runTest {
            assertEquals(null to 2, boundAsTheRepairEnds(beforeTheWrite = false))
        }

    /**
     * A repair that binds the service as it ends and still comes to STUCK, as one putting our
     * entry back may; the bind is seen [beforeTheWrite] of the repair's stage or after it. Then the
     * service crashes again: the repair after the first, and how many repairs ran.
     */
    private fun TestScope.boundAsTheRepairEnds(beforeTheWrite: Boolean): Pair<RepairStage?, Int> {
        held = true
        repairing = {
            service.value = Any()
            // The collector sees the bind while the repair is still under way.
            if (beforeTheWrite) yield()
            RepairResult.STUCK
        }
        val auto = autoSetup()
        auto.start()
        runCurrent()
        auto.repairStuck()
        runCurrent()
        val after = auto.state.value.repair
        service.value = null
        auto.repairStuck()
        runCurrent()
        return after to repairs
    }

    @Test
    fun `a bind while turning on ends clears a stuck repair for good, and the next crash is repaired`() =
        onThreads { scope ->
            val auto = stuck(scope)
            // Turning on ends reading the helper's state, as it has read its own.
            stateRead.arm()
            boundWhileHeld(auto, stateRead, auto.reopen())
            val bound = auto.state.value.repair
            service.value = null
            bounded { auto.repairStuck().join() }
            assertEquals(null to 2, bound to repairs)
        }

    @Test
    fun `a bind while turning on starts clears a stuck repair for good`() =
        onThreads { scope ->
            val auto = stuck(scope)
            // The user's agreement checks the permission first, then turning on, as it has read its own state.
            heldCheck.arm(skip = 1)
            boundWhileHeld(auto, heldCheck, auto.reopen())
            assertEquals(null, auto.state.value.repair)
        }

    @Test
    fun `a bind while the helper is asked clears a stuck repair for good`() =
        onThreads { scope ->
            val auto = stuck(scope)
            // The permission was taken back since: the helper is asked again.
            held = false
            heldCheck.arm()
            boundWhileHeld(auto, heldCheck, auto.reprobe())
            assertEquals(null to true, auto.state.value.repair to held)
        }

    @Test
    fun `a bind while a refused write asks the helper again clears a stuck repair for good`() =
        onThreads { scope ->
            val auto = stuck(scope)
            // The write is refused: turning on ends asking the helper again, as it has read its own state.
            switching = SwitchResult.REFUSED
            stateRead.arm()
            boundWhileHeld(auto, stateRead, auto.reopen())
            assertEquals(null to PID, auto.state.value.repair to auto.state.value.regranted)
        }

    @Test
    fun `a bind as a spent budget is read clears its keeps stopping, and the next crash is repaired`() =
        onThreads { scope ->
            held = true
            val heldLog =
                object : RepairLog by log {
                    override fun read(): List<Long> {
                        budgetRead.pass()
                        return log.read()
                    }
                }
            budget = RepairBudget(heldLog, { now }, limit = 1, windowMs = WINDOW_MS)
            val watched = Watched(service)
            val auto = autoSetup(scope, watched)
            bounded { auto.start().join() }
            bounded { service.subscriptionCount.first { it >= 1 } }
            bounded { auto.repairStuck().join() }
            // The budget is spent: the next repair has read the service twice, and is held at the budget.
            budgetRead.arm()
            val spent = auto.repairStuck()
            assertTrue("the repair reached the hold", budgetRead.reached.await(TIMEOUT_S, TimeUnit.SECONDS))
            watched.handled.drainPermits()
            service.value = Any()
            assertTrue("the watch handled the bind", watched.handled.tryAcquire(TIMEOUT_S, TimeUnit.SECONDS))
            budgetRead.letGo()
            bounded { spent.join() }
            val bound = auto.state.value.repair
            service.value = null
            now += WINDOW_MS
            bounded { auto.repairStuck().join() }
            assertEquals(null to 2, bound to repairs)
        }

    /** On [scope], started with the helper connected, and a repair got stuck: the service is not bound. */
    private fun stuck(scope: CoroutineScope): AutoSetup {
        held = true
        switching = SwitchResult.NOT_KEPT
        repairing = { RepairResult.STUCK }
        helper.set(FakeHelperPort.connected(PID))
        val auto = autoSetup(scope)
        bounded { auto.start().join() }
        bounded { service.subscriptionCount.first { it >= 1 } }
        bounded { auto.repairStuck().join() }
        assertEquals(RepairStage.STUCK, auto.state.value.repair)
        return auto
    }

    /** While [step] is held at [hold], the system binds the service, which clears the repair; then [step] goes on. */
    private fun boundWhileHeld(
        auto: AutoSetup,
        hold: Hold,
        step: Job,
    ) {
        assertTrue("the step reached the hold", hold.reached.await(TIMEOUT_S, TimeUnit.SECONDS))
        service.value = Any()
        bounded { auto.state.first { it.repair == null } }
        hold.letGo()
        bounded { step.join() }
    }

    /** [block] with a scope on real threads: a step held there holds only its own thread. */
    private fun onThreads(block: (CoroutineScope) -> Unit) {
        val threads = Executors.newFixedThreadPool(THREADS)
        val scope = CoroutineScope(SupervisorJob() + threads.asCoroutineDispatcher())
        try {
            block(scope)
        } finally {
            stateRead.letGo()
            heldCheck.letGo()
            scope.cancel()
            threads.shutdown()
        }
        assertTrue("the threads ended", threads.awaitTermination(TIMEOUT_S, TimeUnit.SECONDS))
    }

    private fun <T> bounded(block: suspend CoroutineScope.() -> T): T =
        runBlocking { withTimeout(TimeUnit.SECONDS.toMillis(TIMEOUT_S)) { block() } }

    /** [inner] as a watch sees it: [handled] counts each value a watch has handled. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private class Watched(
        private val inner: StateFlow<Any?>,
    ) : StateFlow<Any?> by inner {
        val handled = Semaphore(0)

        override suspend fun collect(collector: FlowCollector<Any?>): Nothing =
            inner.collect {
                collector.emit(it)
                handled.release()
            }
    }

    /** A call that passes until [arm]ed; then, after [skip] more pass, the next one waits until [letGo]. */
    private class Hold {
        private val left = AtomicInteger(-1)
        val reached = CountDownLatch(1)
        private val gone = CountDownLatch(1)

        fun arm(skip: Int = 0) {
            left.set(skip)
        }

        fun pass() {
            if (left.getAndDecrement() != 0) return
            reached.countDown()
            check(gone.await(TIMEOUT_S, TimeUnit.SECONDS)) { "the held call was not let go" }
        }

        fun letGo() {
            gone.countDown()
        }
    }

    private companion object {
        const val THREADS = 4
        const val WINDOW_MS = 600_000L
        const val MINUTE_MS = 60_000L
        const val TIMEOUT_S = 20L
        const val CONNECT_MS = 10_000L
        const val PID = 4_321
    }
}
