package dev.phoneagent.app.setup

import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.LaunchConfig
import dev.phoneagent.app.adb.LaunchKind
import dev.phoneagent.app.adb.LaunchOutcome
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.helper.HelperState
import dev.phoneagent.core.adb.PortSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A launch that fails with neither an outcome nor cancellation, as the setup shows it (wp04's
 * ReviewLaunchProbe, fix05's ReviewCrossProbe): with the default [LaunchConfig], through
 * [HelperAutoLaunch] and [SetupMonitor].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LaunchFailureTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val config = LaunchConfig()
    private val reports = MutableStateFlow<LaunchReport?>(null)
    private val rounds = MutableStateFlow(0L)
    private val helper = FakeHelperPort()

    /** What the next launches do, in order; then NoHandoff. */
    private val next = ArrayDeque<() -> LaunchOutcome>()
    private var launches = 0

    /** What reached the launch scope's handler: failures no report says anything about. */
    private val crashes = mutableListOf<Throwable>()

    private val retry = StepView(SetupStep.HELPER, StepStatus.TODO, SetupIssue.UNEXPECTED_FAILURE, listOf(RETRY))

    private fun TestScope.autoLaunch(): HelperAutoLaunch {
        val crashed = CoroutineExceptionHandler { _, failure -> crashes += failure }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + crashed)
        val launch: suspend () -> LaunchOutcome = {
            launches++
            (next.removeFirstOrNull() ?: { LaunchOutcome.NoHandoff(0) })()
        }
        return HelperAutoLaunch(helper, launch, scope, config, reports, rounds) { testScheduler.currentTime }
    }

    private inner class Source : FactSource {
        override fun read(): SetupFacts =
            NO_HELPER.copy(helperConnected = helper.state is HelperState.Connected, launch = reports.value)

        override fun launches(): LaunchMark = LaunchMark(reports.value, rounds.value)

        // As AndroidFacts watches them.
        override val changes: Flow<Unit> = merge(reports.map {}, rounds.map {})
    }

    private fun TestScope.monitor(auto: HelperAutoLaunch): SetupMonitor =
        SetupMonitor(
            Source(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            SetupConfig(),
            { auto.retryNow() },
            { "" },
        )

    private fun launched(): LaunchOutcome {
        helper.set(FakeHelperPort.connected())
        return LaunchOutcome.Launched(FakeHelperPort.connected().pid, PortSource.MDNS)
    }

    /** Process start as in the app: start(), the orphan-resume wait, the first launch. */
    private fun TestScope.started(): HelperAutoLaunch =
        autoLaunch().also {
            it.start()
            advanceTimeBy(config.orphanResumeMs + 1)
            runCurrent()
        }

    /** The helper started at process start dies after the early-exit window: a relaunch follows. */
    private fun TestScope.relaunchFailingWith(failure: Throwable) {
        next += ::launched
        next += { throw failure }
        started()
        advanceTimeBy(config.earlyExitWindowMs + 1)
        helper.set(FakeHelperPort.died())
        runCurrent()
        advanceTimeBy(HOUR_MS)
        runCurrent()
        assertEquals(2, launches)
        assertEquals(emptyList<Throwable>(), crashes)
        assertEquals(LaunchKind.UNEXPECTED_FAILURE, reports.value?.kind)
        assertEquals(retry, NO_HELPER.copy(launch = reports.value).step(SetupStep.HELPER))
    }

    @Test
    fun `a relaunch that throws is reported, and the helper step offers Retry`() =
        runTest {
            relaunchFailingWith(IllegalStateException("launcher bug"))
        }

    @Test
    fun `a relaunch that fails as NsdAdbServiceFinder's legacy resolve rethrows is reported too`() =
        runTest {
            // NsdAdbServiceFinder.legacyResolution: "An incomplete service or a listener in use".
            relaunchFailingWith(IllegalArgumentException("listener already in use"))
        }

    @Test
    fun `a relaunch that cannot link a class this ROM lacks is reported too`() =
        runTest {
            relaunchFailingWith(NoClassDefFoundError("a class this ROM lacks"))
        }

    @Test
    fun `a relaunch whose class failed to initialize is reported too`() =
        runTest {
            relaunchFailingWith(ExceptionInInitializerError(IllegalStateException("a static block")))
        }

    @Test
    fun `an error of the VM itself is not caught, so it reaches the scope and the last report stands`() =
        runTest {
            next += ::launched
            next += { throw StackOverflowError("deep") }
            started()
            advanceTimeBy(config.earlyExitWindowMs + 1)
            helper.set(FakeHelperPort.died())
            runCurrent()
            advanceTimeBy(HOUR_MS)
            runCurrent()
            assertEquals(2, launches)
            assertEquals(listOf(StackOverflowError::class.java), crashes.map { it.javaClass })
            assertEquals(LaunchKind.LAUNCHED, reports.value?.kind)
        }

    @Test
    fun `a retry whose launch throws stops retrying, and offers Retry again`() =
        runTest {
            next += { LaunchOutcome.NoHandoff(config.handoffTimeoutMs) }
            next += { error("launcher bug") }
            val auto = started()
            val monitor = monitor(auto)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(
                SetupIssue.NO_HANDOFF,
                monitor.state.value
                    ?.view
                    ?.current
                    ?.issue,
            )
            advanceTimeBy(config.minLaunchIntervalMs)
            monitor.retry()
            runCurrent()
            assertEquals(2, launches)
            assertEquals(emptyList<Throwable>(), crashes)
            assertEquals(false, monitor.state.value?.retrying)
            assertEquals(
                retry,
                monitor.state.value
                    ?.view
                    ?.current,
            )
        }

    @Test
    fun `a retry whose round of launches ends with no report stops retrying too`() =
        runTest {
            next += { LaunchOutcome.NoHandoff(config.handoffTimeoutMs) }
            // An error of the VM itself: launchLogged does not catch it, so the round reports nothing.
            next += { throw StackOverflowError("deep") }
            val auto = started()
            val monitor = monitor(auto)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            val before = reports.value
            advanceTimeBy(config.minLaunchIntervalMs)
            monitor.retry()
            runCurrent()
            assertEquals(2, launches)
            assertEquals(1, crashes.size)
            assertEquals(before, reports.value)
            assertEquals(false, monitor.state.value?.retrying)
        }
}

private val RETRY = SetupAction.RETRY_LAUNCH
private const val HOUR_MS = 3_600_000L
private const val TIMEOUT_S = 60L
