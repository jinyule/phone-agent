package dev.phoneagent.app.setup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperAutoLaunch
import dev.phoneagent.app.adb.LaunchConfig
import dev.phoneagent.app.adb.LaunchOutcome
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.pairingRecordOf
import dev.phoneagent.core.adb.AdbEndpoint
import dev.phoneagent.core.adb.ConnectFailure
import dev.phoneagent.core.adb.ConnectResult
import dev.phoneagent.core.adb.PairedDevice
import dev.phoneagent.core.adb.PairingResult
import dev.phoneagent.core.adb.PortSearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
 * When a refusal persists (design §8.2): the pairing record counts the refusals in a row across
 * process starts, which each start the launches' own count over. Each process here has its own
 * [HelperAutoLaunch] and [AndroidFacts] over the app's one pairing record.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RefusalsAcrossProcessesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val record = pairingRecordOf(app)
    private val launches = LaunchConfig()
    private val helper = FakeHelperPort()

    /** What the record gets from a search that ended on UNAUTHORIZED, as BuiltinAdb hands it on. */
    private val refusedSearch =
        PortSearchResult.Failed(
            ConnectResult.Failed(ConnectFailure.UNAUTHORIZED, "refused"),
            listOf(AdbEndpoint("127.0.0.1", PORT)),
            null,
        )

    /** A launch that adbd refuses, recorded as BuiltinAdb records it. */
    private val refused: suspend () -> LaunchOutcome = {
        record.searchEnded(refusedSearch)
        LaunchOutcome.Unauthorized
    }

    /** One app process: its launches and its facts. */
    private inner class AppProcess(
        test: TestScope,
        private val config: SetupConfig,
        launch: suspend () -> LaunchOutcome,
    ) {
        val reports = MutableStateFlow<LaunchReport?>(null)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val auto = HelperAutoLaunch(helper, launch, scope, launches, reports) { test.testScheduler.currentTime }
        private val facts =
            AndroidFacts(
                app,
                lazyOf(helper),
                reports,
                MutableStateFlow(0L),
                MutableStateFlow(null),
                idlePairing(),
                noAutoSetup(),
                noSurfaces(),
                config,
                notUnpairing(),
                noKeyLeft(),
            )

        /** The helper step as the setup shows it now: its status and issue. */
        fun helper(): Pair<StepStatus, SetupIssue?> {
            val view = SetupSteps(config).evaluate(facts.read()).steps.single { it.step == SetupStep.HELPER }
            return view.status to view.issue
        }
    }

    /** Starts [process] and runs its first launch, at process start. */
    private fun TestScope.firstLaunch(process: AppProcess) {
        process.auto.start()
        advanceTimeBy(launches.orphanResumeMs + 1)
        runCurrent()
    }

    /** The user taps Retry in [process]: one more launch, after the least interval. */
    private fun TestScope.retry(process: AppProcess) {
        process.auto.retryNow()
        advanceTimeBy(launches.minLaunchIntervalMs + 1)
        runCurrent()
    }

    private fun paired() = record.pairingEnded(PairingResult.Paired(PairedDevice("adb-guid")), "fingerprint")

    @Test
    fun `three processes refused once each - from the second one on the refusal persists`() =
        runTest {
            paired()
            val seen = mutableListOf<Pair<StepStatus, SetupIssue?>>()
            repeat(3) {
                val process = AppProcess(this, SetupConfig(), refused)
                seen += process.helper()
                firstLaunch(process)
                seen += process.helper()
                process.scope.cancel()
            }
            val working = StepStatus.WORKING to SetupIssue.UNAUTHORIZED_RETRYING
            val persists = StepStatus.TODO to SetupIssue.UNAUTHORIZED_PERSISTENT
            assertEquals(
                listOf(
                    StepStatus.WORKING to null,
                    StepStatus.TODO to SetupIssue.UNAUTHORIZED_RETRY,
                    working,
                    persists,
                    working,
                    persists,
                ),
                seen,
            )
        }

    @Test
    fun `with three refusals to persist, they add up across two processes`() =
        runTest {
            paired()
            val config = SetupConfig(unauthorizedRepeats = 3)
            val retry = StepStatus.TODO to SetupIssue.UNAUTHORIZED_RETRY
            val first = AppProcess(this, config, refused)
            firstLaunch(first)
            assertEquals(retry, first.helper())
            first.scope.cancel()
            val second = AppProcess(this, config, refused)
            firstLaunch(second)
            assertEquals(retry, second.helper())
            retry(second)
            assertEquals(StepStatus.TODO to SetupIssue.UNAUTHORIZED_PERSISTENT, second.helper())
            second.scope.cancel()
        }

    @Test
    fun `within one process a launch that connects starts the count over`() =
        runTest {
            paired()
            var connects = 0
            val connectsOnce: suspend () -> LaunchOutcome = {
                if (connects++ == 1) {
                    record.connectionEnded(PORT, LaunchOutcome.AlreadyConnected)
                    LaunchOutcome.AlreadyConnected
                } else {
                    refused()
                }
            }
            val process = AppProcess(this, SetupConfig(), connectsOnce)
            firstLaunch(process)
            retry(process)
            retry(process)
            assertEquals(3, connects)
            assertEquals(StepStatus.TODO to SetupIssue.UNAUTHORIZED_RETRY, process.helper())
            process.scope.cancel()
        }

    @Test
    fun `pairing again starts the count over, so the refusal no longer persists, in this process and the next`() =
        runTest {
            paired()
            val retry = StepStatus.TODO to SetupIssue.UNAUTHORIZED_RETRY
            val persists = StepStatus.TODO to SetupIssue.UNAUTHORIZED_PERSISTENT
            val first = AppProcess(this, SetupConfig(), refused)
            firstLaunch(first)
            retry(first)
            assertEquals(persists, first.helper())
            paired()
            assertEquals("at once", retry, first.helper())
            retry(first)
            assertEquals("one refusal since", retry, first.helper())
            first.scope.cancel()
            paired()
            val next = AppProcess(this, SetupConfig(), refused)
            assertEquals("no refusal before", StepStatus.WORKING to null, next.helper())
            firstLaunch(next)
            assertEquals(retry, next.helper())
            retry(next)
            assertEquals(persists, next.helper())
            next.scope.cancel()
        }
}

private const val PORT = 37_000
private const val TIMEOUT_S = 60L
