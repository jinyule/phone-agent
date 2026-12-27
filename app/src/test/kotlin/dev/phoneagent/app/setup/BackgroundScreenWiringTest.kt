package dev.phoneagent.app.setup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.adapters.surface.FakeDevice
import dev.phoneagent.app.adapters.surface.FakeSource
import dev.phoneagent.app.adapters.surface.HelperSurfaces
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ports.SurfaceCapability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** The setup reads and probes the app's own agent displays ([AppSurfaces]), those the tasks use. */
@RunWith(RobolectricTestRunner::class)
class BackgroundScreenWiringTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scope = CoroutineScope(SupervisorJob())
    private val probes = Semaphore(0)
    private val source = FakeSource()
    private var before: SetupCoordinator? = null

    @Before
    fun installed() {
        // The process's coordinator outlives a test's application: this test has its own.
        before = ReflectionHelpers.getStaticField(SetupCoordinator::class.java, "instance")
        ReflectionHelpers.setStaticField(SetupCoordinator::class.java, "instance", null)
        source.helper = FakeHelperCore().apply { onCall = { if (it == "probe") probes.release() } }
        AppSurfaces.install(app, HelperSurfaces(source, FakeDevice(), scope))
    }

    @After
    fun stopped() {
        scope.cancel()
        ReflectionHelpers.setStaticField(SetupCoordinator::class.java, "instance", before)
    }

    @Test
    fun `the setup reads the capability of the app's agent displays`() {
        val monitor = SetupMonitor.of(app, scope)
        val capability =
            runBlocking {
                withTimeoutOrNull(WAIT_MS) {
                    monitor.state
                        .first { it?.facts?.capability is SurfaceCapability.Available }
                        ?.facts
                        ?.capability
                }
            }
        assertEquals(SurfaceCapability.Available(concurrentTasks = false), capability)
    }

    @Test
    fun `probe again has the app's agent displays probed again`() {
        val first = probes.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS)
        runBlocking { AppSurfaces.of(app).capability.first { it is SurfaceCapability.Available } }
        SetupCoordinator
            .of(app)
            .autoSetup.actions
            .reprobe()
        val again = probes.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS)
        assertEquals("probed at first, probed again", true to true, first to again)
    }
}

/** Only ends a wait for what does not come. */
private const val WAIT_MS = 10_000L

/** The whole test, longer than its waits. */
private const val TIMEOUT_S = 60L
