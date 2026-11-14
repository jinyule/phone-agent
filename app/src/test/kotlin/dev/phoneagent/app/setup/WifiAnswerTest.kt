package dev.phoneagent.app.setup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.LaunchReport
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * While the system has not answered about Wi-Fi yet, the setup holds at the Wi-Fi step (wp04 N2):
 * on a phone with no Wi-Fi and the steps after it to do, the current step stays Wi-Fi as the
 * answer comes, the first time and on coming back after the monitor stopped watching.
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
                    config,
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
}

private const val TIMEOUT_S = 60L
