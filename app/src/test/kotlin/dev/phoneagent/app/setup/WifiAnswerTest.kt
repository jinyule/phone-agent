package dev.phoneagent.app.setup

import android.app.Application
import android.net.BlockingNetwork
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.helper.HelperState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * While the system has not answered about Wi-Fi yet, the setup holds at the Wi-Fi step:
 * on a phone with no Wi-Fi and the steps after it to do, the current step stays Wi-Fi as the
 * answer comes, the first time and on coming back after the monitor stopped watching. While
 * nothing watches, as after a watch that failed, no answer is coming: Wi-Fi is unknown and holds
 * nothing up, and what was seen before does not count.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WifiAnswerTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val config = SetupConfig()

    @Test
    fun `without Wi-Fi the current step is Wi-Fi throughout, with no other step in between`() =
        runTest {
            val facts =
                AndroidFacts(
                    app,
                    lazyOf(FakeHelperPort()),
                    MutableStateFlow<LaunchReport?>(null),
                    MutableStateFlow(0L),
                    MutableStateFlow(null),
                    idlePairing(),
                    noAutoSetup(),
                    noSurfaces(),
                    config,
                    notUnpairing(),
                    noKeyLeft(),
                )
            val io = StandardTestDispatcher(testScheduler)
            val monitor = SetupMonitor(facts, backgroundScope, io, config, {}, { "" })
            val seen = mutableListOf<Pair<SetupStep, StepStatus>>()

            fun TestScope.visit(): Job =
                backgroundScope.launch {
                    monitor.state.collect { state -> state?.view?.current?.let { seen += it.step to it.status } }
                }
            val first = visit()
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            first.cancel()
            advanceTimeBy(config.keepWatchingMs + 1)
            runCurrent()
            visit()
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            val waiting = SetupStep.WIFI to StepStatus.WORKING
            val none = SetupStep.WIFI to StepStatus.TODO
            // Coming back shows the state last read first, then reads again.
            assertEquals(listOf(waiting, none, none, waiting, none), seen)
        }

    @Test
    fun `while watching keeps failing, Wi-Fi is unknown and the setup is at the step to do`() =
        runTest {
            val monitor = watched(FlakyListener(failing = true))
            runCurrent()
            assertEquals(0, callbacks().size)
            val unknown = StepView(SetupStep.WIFI, StepStatus.UNKNOWN)
            val toDo = SetupStep.DEVELOPER_OPTIONS to StepStatus.TODO
            assertEquals(unknown to toDo, wifiAndCurrent(monitor))
            advanceTimeBy(HOUR_MS)
            runCurrent()
            monitor.refresh()
            runCurrent()
            advanceTimeBy(HOUR_MS)
            runCurrent()
            assertEquals(0, callbacks().size)
            assertEquals(unknown to toDo, wifiAndCurrent(monitor))
        }

    @Test
    fun `a Wi-Fi network seen before a registration failed does not count in the next watch`() =
        runTest {
            // The network callback is registered first: the system reports Wi-Fi before the next one fails.
            val flaky =
                FlakyListener(failing = true) { callbacks().singleOrNull()?.onAvailable(ShadowNetwork.newInstance(3)) }
            val monitor = watched(flaky)
            runCurrent()
            assertEquals(0, callbacks().size)
            // Wi-Fi went while nothing watched; the next watch works, and no network is reported to it.
            flaky.failing = false
            monitor.refresh()
            runCurrent()
            advanceTimeBy(HOUR_MS)
            runCurrent()
            assertEquals(1, callbacks().size)
            assertEquals(
                false,
                monitor.state.value
                    ?.facts
                    ?.wifi,
            )
        }

    @Test
    fun `once a watch works again after one failed, coming back awaits the answer as before`() =
        runTest {
            val flaky = FlakyListener(failing = true)
            val monitor = watched(flaky, collect = false)
            val seen = mutableListOf<Pair<SetupStep, StepStatus>>()

            fun TestScope.visit(): Job =
                backgroundScope.launch {
                    monitor.state.collect { state -> state?.view?.current?.let { seen += it.step to it.status } }
                }
            val first = visit()
            runCurrent()
            flaky.failing = false
            monitor.refresh()
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            first.cancel()
            advanceTimeBy(config.keepWatchingMs + 1)
            runCurrent()
            seen.clear()
            visit()
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            val waiting = SetupStep.WIFI to StepStatus.WORKING
            val none = SetupStep.WIFI to StepStatus.TODO
            // As the first visit after one that never failed: the state last read, then awaiting, then none.
            assertEquals(listOf(none, waiting, none), seen)
        }

    @Test
    fun `a callback the system dispatched before a watch failed counts for no later watch`() =
        runTest {
            val network = BlockingNetwork()
            val failure = AtomicReference<Throwable?>()
            var worker: Thread? = null
            // The callback has entered the network set when the next registration fails.
            val flaky =
                FlakyListener(failing = true) {
                    val dispatched = callbacks().single()
                    // Whatever the callback throws, also once released, is handed to the test thread.
                    worker =
                        thread(start = false, isDaemon = true) { dispatched.onAvailable(network) }.apply {
                            setUncaughtExceptionHandler { _, failed -> failure.set(failed) }
                            start()
                        }
                    assertTrue(
                        "the callback is in the set",
                        network.entered.await(BlockingNetwork.WAIT_S, TimeUnit.SECONDS),
                    )
                }
            val monitor = watched(flaky)
            try {
                runCurrent()
                assertEquals(0, callbacks().size)
                assertEquals(StepView(SetupStep.WIFI, StepStatus.UNKNOWN), wifiAndCurrent(monitor).first)
            } finally {
                network.release.countDown()
                worker?.join(TimeUnit.SECONDS.toMillis(BlockingNetwork.WAIT_S))
            }
            assertFalse("the callback ended", worker?.isAlive ?: true)
            failure.get()?.let { throw AssertionError("the callback failed on its thread", it) }
            flaky.failing = false
            monitor.refresh()
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            assertEquals(1, callbacks().size)
            assertEquals(
                false,
                monitor.state.value
                    ?.facts
                    ?.wifi,
            )
        }

    @Test
    fun `a callback of a watch that failed, run while the next one watches, counts for neither`() =
        runTest {
            var dispatched: ConnectivityManager.NetworkCallback? = null
            val flaky = FlakyListener(failing = true) { dispatched = callbacks().single() }
            val monitor = watched(flaky)
            runCurrent()
            flaky.failing = false
            monitor.refresh()
            runCurrent()
            assertEquals(1, callbacks().size)
            assertNotSame("the next watch has its own callback", dispatched, callbacks().single())
            checkNotNull(dispatched).onAvailable(ShadowNetwork.newInstance(3))
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            assertEquals(
                false,
                monitor.state.value
                    ?.facts
                    ?.wifi,
            )
        }

    @Test
    fun `a callback of a watch that was left, run once the page is back, does not count`() =
        runTest {
            val monitor = watched(FakeHelperPort(), collect = false)
            val first = backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            val dispatched = callbacks().single()
            first.cancel()
            advanceTimeBy(config.keepWatchingMs + 1)
            runCurrent()
            assertEquals(0, callbacks().size)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(1, callbacks().size)
            dispatched.onAvailable(ShadowNetwork.newInstance(3))
            runCurrent()
            advanceTimeBy(config.wifiAnswerMs + 1)
            runCurrent()
            assertEquals(
                false,
                monitor.state.value
                    ?.facts
                    ?.wifi,
            )
        }

    private fun callbacks() = shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks

    /** The Wi-Fi step and the current step, as the monitor last derived them. */
    private fun wifiAndCurrent(monitor: SetupMonitor): Pair<StepView?, Pair<SetupStep, StepStatus>?> {
        val view = monitor.state.value?.view
        return view?.steps?.first { it.step == SetupStep.WIFI } to view?.current?.let { it.step to it.status }
    }

    /** A monitor over the app's facts with [helper], collected in the background when [collect]. */
    private fun TestScope.watched(
        helper: HelperLauncher.Helper,
        collect: Boolean = true,
    ): SetupMonitor {
        val facts =
            AndroidFacts(
                app,
                lazyOf(helper),
                MutableStateFlow<LaunchReport?>(null),
                MutableStateFlow(0L),
                MutableStateFlow(null),
                idlePairing(),
                noAutoSetup(),
                noSurfaces(),
                config,
                notUnpairing(),
                noKeyLeft(),
            )
        val monitor = SetupMonitor(facts, backgroundScope, StandardTestDispatcher(testScheduler), config, {}, { "" })
        if (collect) backgroundScope.launch { monitor.state.collect {} }
        return monitor
    }

    /** A helper whose listener registration throws while [failing], after [before]; otherwise a fake's. */
    private class FlakyListener(
        var failing: Boolean,
        private val helper: FakeHelperPort = FakeHelperPort(),
        private val before: () -> Unit = {},
    ) : HelperLauncher.Helper by helper {
        override fun addListener(listener: (HelperState) -> Unit): AutoCloseable {
            if (failing) {
                before()
                error("helper listener failed")
            }
            return helper.addListener(listener)
        }
    }
}

private const val HOUR_MS = 3_600_000L

private const val TIMEOUT_S = 60L
