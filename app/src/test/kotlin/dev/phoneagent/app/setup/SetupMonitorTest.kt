package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.LaunchKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SetupMonitorTest {
    private class FakeSource(
        var facts: SetupFacts,
    ) : FactSource {
        val emitted = MutableSharedFlow<Unit>()
        var reads = 0
        var rounds = 0L

        override fun read(): SetupFacts {
            reads++
            return facts
        }

        override fun launches(): LaunchMark = LaunchMark(facts.launch, rounds)

        override val changes: Flow<Unit> = emitted
    }

    private val config = SetupConfig(keepWatchingMs = 5_000)
    private val source = FakeSource(SET_UP)
    private var retried = 0

    private fun TestScope.monitor(): SetupMonitor =
        SetupMonitor(
            source = source,
            scope = backgroundScope,
            io = StandardTestDispatcher(testScheduler),
            config = config,
            retryLaunch = { retried++ },
            diagnose = { "diagnostics of ${it.facts.helperConnected}" },
        )

    private fun TestScope.watch(monitor: SetupMonitor) = backgroundScope.launch { monitor.state.collect {} }

    @Test
    fun `nothing is read before someone watches, then the facts with their steps`() =
        runTest {
            val monitor = monitor()
            runCurrent()
            assertNull(monitor.state.value)
            assertEquals(0, source.reads)
            watch(monitor)
            runCurrent()
            assertEquals(SetupState(SET_UP, STEPS.evaluate(SET_UP)), monitor.state.value)
            assertEquals(1, source.reads)
        }

    @Test
    fun `a change the source reports reads the facts again`() =
        runTest {
            val monitor = monitor()
            watch(monitor)
            runCurrent()
            source.facts = NO_HELPER
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(SetupState(NO_HELPER, STEPS.evaluate(NO_HELPER)), monitor.state.value)
        }

    @Test
    fun `a refresh reads the facts again`() =
        runTest {
            val monitor = monitor()
            watch(monitor)
            runCurrent()
            source.facts = NO_HELPER
            monitor.refresh()
            runCurrent()
            assertEquals(NO_HELPER, monitor.state.value?.facts)
            assertEquals(2, source.reads)
        }

    @Test
    fun `it stops watching the configured time after the last watcher left`() =
        runTest {
            val monitor = monitor()
            val watcher = watch(monitor)
            runCurrent()
            assertEquals(1, source.emitted.subscriptionCount.value)
            watcher.cancel()
            advanceTimeBy(config.keepWatchingMs - 1)
            runCurrent()
            assertEquals(1, source.emitted.subscriptionCount.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(0, source.emitted.subscriptionCount.value)
        }

    @Test
    fun `a retry asks for a launch on the io dispatcher, not on the caller`() =
        runTest {
            val monitor = monitor()
            monitor.retry()
            assertEquals(0, retried)
            runCurrent()
            assertEquals(1, retried)
        }

    @Test
    fun `a retry shows until the next launch report or a helper, not after`() =
        runTest {
            val before = report(LaunchKind.NO_HANDOFF, atMs = 1)
            source.facts = NO_HELPER.copy(launch = before)
            val monitor = monitor()
            watch(monitor)
            runCurrent()
            assertEquals(false, monitor.state.value?.retrying)
            monitor.retry()
            runCurrent()
            assertEquals(true, monitor.state.value?.retrying)
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(true, monitor.state.value?.retrying)
            source.facts = NO_HELPER.copy(launch = before.copy(atMs = 2))
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(false, monitor.state.value?.retrying)
            source.facts = NO_HELPER.copy(launch = before)
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(false, monitor.state.value?.retrying)
        }

    @Test
    fun `a retry waits from the launches when it was asked for, not from the state last read`() =
        runTest {
            val before = report(LaunchKind.NO_HANDOFF, atMs = 1)
            source.facts = NO_HELPER.copy(launch = before)
            val monitor = monitor()
            watch(monitor)
            runCurrent()
            // A later report, which the monitor has not read yet.
            source.facts = NO_HELPER.copy(launch = before.copy(atMs = 2))
            monitor.retry()
            runCurrent()
            assertEquals(
                before.copy(atMs = 2),
                monitor.state.value
                    ?.facts
                    ?.launch,
            )
            assertEquals(true, monitor.state.value?.retrying)
        }

    @Test
    fun `a round of launches that ends ends the retry, also without a report`() =
        runTest {
            source.facts = NO_HELPER.copy(launch = report(LaunchKind.NO_HANDOFF))
            val monitor = monitor()
            watch(monitor)
            runCurrent()
            monitor.retry()
            runCurrent()
            assertEquals(true, monitor.state.value?.retrying)
            source.rounds++
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(false, monitor.state.value?.retrying)
        }

    @Test
    fun `a helper that connects ends the retry`() =
        runTest {
            source.facts = NO_HELPER
            val monitor = monitor()
            watch(monitor)
            runCurrent()
            monitor.retry()
            runCurrent()
            assertEquals(true, monitor.state.value?.retrying)
            source.facts = SET_UP
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(false, monitor.state.value?.retrying)
        }

    @Test
    fun `the diagnostics are for the state now, and there are none before the first read`() =
        runTest {
            val monitor = monitor()
            assertNull(monitor.diagnostics())
            watch(monitor)
            runCurrent()
            assertEquals("diagnostics of true", monitor.diagnostics())
            source.facts = NO_HELPER
            monitor.refresh()
            runCurrent()
            assertEquals("diagnostics of false", monitor.diagnostics())
        }

    @Test
    fun `the steps follow the configured tunables`() =
        runTest {
            val strict = SetupConfig(unauthorizedRepeats = 1)
            source.facts = NO_HELPER.copy(refusals = 1, launch = report(LaunchKind.UNAUTHORIZED))
            val monitor =
                SetupMonitor(source, backgroundScope, StandardTestDispatcher(testScheduler), strict, {}, { "" })
            watch(monitor)
            runCurrent()
            assertEquals(
                SetupIssue.UNAUTHORIZED_PERSISTENT,
                monitor.state.value
                    ?.view
                    ?.current
                    ?.issue,
            )
        }
}
