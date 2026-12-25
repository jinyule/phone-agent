package dev.phoneagent.app.setup

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.app.service.AgentAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.util.ReflectionHelpers

/**
 * The accessibility step as the setup page shows it, from the real service's lifecycle through the
 * process-wide registration ([AgentAccessibility]) and the monitor's reads: running whenever the
 * system has our service connected, whatever the order of connecting, unbinding and destroying;
 * not bound while the system has it unbound (as it does, for one, while a UiAutomation connection
 * that does not keep accessibility services is open). Everything runs on the test's main thread,
 * where the system runs a service's lifecycle: the monitor's coroutines run when [shown] runs them.
 */
@RunWith(RobolectricTestRunner::class)
class ServiceConnectionStepTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val config = SetupConfig()
    private val facts =
        AndroidFacts(
            app,
            lazyOf(FakeHelperPort()),
            MutableStateFlow<LaunchReport?>(null),
            MutableStateFlow(0L),
            AgentAccessibility.host,
            idlePairing(),
            noAutoSetup(),
            noSurfaces(),
            config,
            notUnpairing(),
            noKeyLeft(),
        )
    private val services = mutableListOf<ServiceController<AgentAccessibilityService>>()
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val scope = CoroutineScope(dispatcher)

    @After
    fun reset() {
        scope.cancel()
        services.forEach { it.destroy() }
        AgentAccessibility.host.value?.let(AgentAccessibility::detach)
    }

    /** Our service in the accessibility list, as the user turned it on. */
    private fun listed() {
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${app.packageName}/${AgentAccessibilityService::class.java.name}",
        )
    }

    /** A service instance the system created, not connected yet. */
    private fun created(): ServiceController<AgentAccessibilityService> =
        Robolectric.buildService(AgentAccessibilityService::class.java).create().also { services += it }

    /** The system connected [this] instance (`onServiceConnected`, which only the system calls). */
    private fun ServiceController<AgentAccessibilityService>.connect() =
        also {
            ReflectionHelpers.callInstanceMethod<Unit>(get(), "onServiceConnected")
        }

    /** A monitor watched as the page watches it. */
    private fun page(): SetupMonitor {
        val monitor = SetupMonitor(facts, scope, dispatcher, config, {}, { "" })
        scope.launch { monitor.state.collect {} }
        scheduler.runCurrent()
        return monitor
    }

    private fun shown(monitor: SetupMonitor): StepView {
        scheduler.runCurrent()
        return checkNotNull(monitor.state.value).view.steps.single { it.step == SetupStep.ACCESSIBILITY }
    }

    private val running = StepView(SetupStep.ACCESSIBILITY, StepStatus.DONE)

    private fun assertNotBound(step: StepView) {
        assertEquals(StepStatus.TODO, step.status)
        assertEquals(SetupIssue.ACCESSIBILITY_NOT_BOUND, step.issue)
    }

    @Test
    fun `a service connected before the page is made shows running`() {
        listed()
        created().connect()

        assertEquals(running, shown(page()))
    }

    @Test
    fun `a service that connects after the page's first read shows running without probing again`() {
        listed()
        val service = created()
        val monitor = page()
        assertNotBound(shown(monitor))

        service.connect()

        assertEquals(running, shown(monitor))
    }

    @Test
    fun `an old instance unbound and destroyed after a new one connected leaves the new one running`() {
        listed()
        val old = created().connect()
        val monitor = page()
        created().connect()

        old.unbind()
        assertEquals("after the old one's unbind", running, shown(monitor))
        old.destroy()
        assertEquals("after the old one's destroy", running, shown(monitor))
    }

    @Test
    fun `the same instance connected again stays running`() {
        listed()
        val service = created().connect()
        val monitor = page()

        service.connect()

        assertEquals(running, shown(monitor))
    }

    @Test
    fun `reading again with the service running keeps it running`() {
        listed()
        created().connect()
        val monitor = page()

        monitor.refresh()

        assertEquals(running, shown(monitor))
    }

    @Test
    fun `a service the system unbound shows not bound until an instance connects again`() {
        listed()
        val first = created().connect()
        val monitor = page()
        assertEquals(running, shown(monitor))

        first.unbind()
        assertNotBound(shown(monitor))
        first.destroy()
        assertNotBound(shown(monitor))

        created().connect()
        assertEquals(running, shown(monitor))
    }

    @Test
    fun `a listed service the system never connected shows not bound`() {
        listed()
        created()

        assertNotBound(shown(page()))
    }
}
