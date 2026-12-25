package dev.phoneagent.app.setup

import android.app.Application
import android.net.ConnectivityManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.app.adb.FakeHelperPort
import dev.phoneagent.app.adb.HelperLauncher
import dev.phoneagent.app.adb.LaunchReport
import dev.phoneagent.app.adb.WirelessDebuggingSetting
import dev.phoneagent.app.helper.HelperState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

/**
 * What a failure in watching or reading the setup leaves: no registration behind, and no failure in
 * the scope the screens give the monitor (the view model's, whose failures end the process).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SetupFailuresTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val resolver = app.contentResolver
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val helper = FakeHelperPort()
    private val config = SetupConfig()
    private val uris =
        listOf(
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            WirelessDebuggingSetting.uri,
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
        )

    /** What reached the scope's handler. */
    private val failures = mutableListOf<Throwable>()

    private fun TestScope.failingScope(): CoroutineScope =
        CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, e -> failures += e },
        )

    /** Network callbacks, content observers and helper listeners registered now. */
    private fun counts(): List<Int> =
        listOf(
            shadowOf(connectivity).networkCallbacks.size,
            uris.sumOf { shadowOf(resolver).getContentObservers(it).size },
            helper.listeners.size,
        )

    private fun facts(helper: Lazy<HelperLauncher.Helper>) =
        AndroidFacts(
            app,
            helper,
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

    /** A source whose reads do what [reads] says, in order, then return [NO_HELPER]. */
    private class Source(
        val reads: ArrayDeque<() -> SetupFacts>,
    ) : FactSource {
        val emitted = MutableSharedFlow<Unit>()
        var count = 0

        override fun read(): SetupFacts {
            count++
            return (reads.removeFirstOrNull() ?: { NO_HELPER })()
        }

        override fun launches(): LaunchMark = LaunchMark(null, 0)

        override val changes: Flow<Unit> = emitted
    }

    /** A source whose watching fails, with what [failure] makes, the first [failing] times it starts. */
    private class FailingWatch(
        val failing: Int,
        val failure: () -> Throwable,
    ) : FactSource {
        val emitted = MutableSharedFlow<Unit>()
        var facts = SET_UP
        var watches = 0

        override fun read(): SetupFacts = facts

        override fun launches(): LaunchMark = LaunchMark(null, 0)

        override val changes: Flow<Unit> =
            flow {
                if (watches++ < failing) throw failure()
                emitAll(emitted)
            }
    }

    /** A source whose watching fails [afterMs] after it started; from then on it reads [NO_HELPER]. */
    private class LateFailingWatch(
        val afterMs: Long,
    ) : FactSource {
        var facts = SET_UP

        override fun read(): SetupFacts = facts

        override fun launches(): LaunchMark = LaunchMark(null, 0)

        override val changes: Flow<Unit> =
            flow {
                delay(afterMs)
                facts = NO_HELPER
                error("cannot register")
            }
    }

    private fun TestScope.monitor(
        source: FactSource,
        scope: CoroutineScope,
    ): SetupMonitor = SetupMonitor(source, scope, StandardTestDispatcher(testScheduler), config, {}, { "" })

    @Test
    fun `registrations are undone the last first, and one that fails undoes those before it`() {
        val log = mutableListOf<String>()

        fun step(name: String): () -> AutoCloseable =
            {
                log += "+$name"
                AutoCloseable { log += "-$name" }
            }
        registered(listOf(step("a"), step("b"), step("c"))).close()
        assertEquals(listOf("+a", "+b", "+c", "-c", "-b", "-a"), log)
        log.clear()
        val failure = IllegalStateException("c failed")
        val thrown =
            runCatching { registered(listOf(step("a"), step("b"), { throw failure }, step("d"))) }.exceptionOrNull()
        assertEquals(failure, thrown)
        assertEquals(listOf("+a", "+b", "-b", "-a"), log)
    }

    @Test
    fun `a registration that fails part way leaves nothing registered`() =
        runTest {
            val scope = failingScope()
            val broken = lazy<HelperLauncher.Helper> { error("helper client failed") }
            scope.launch { facts(broken).changes.collect {} }
            runCurrent()
            assertEquals(1, failures.size)
            assertEquals(listOf(0, 0, 0), counts())
            scope.cancel()
        }

    @Test
    fun `a read that throws keeps the state, logs only the failure's class, and the next change reads again`() =
        runTest {
            ShadowLog.clear()
            val scope = failingScope()
            val source = Source(ArrayDeque(listOf({ SET_UP }, { error("read failed at $SECRET") })))
            val monitor = SetupMonitor(source, scope, StandardTestDispatcher(testScheduler), config, {}, { "" })
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(SET_UP, monitor.state.value?.facts)
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(emptyList<Throwable>(), failures)
            assertEquals(2, source.count)
            assertEquals(SET_UP, monitor.state.value?.facts)
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(NO_HELPER, monitor.state.value?.facts)
            val logged = ShadowLog.getLogs().map { "${it.msg} ${it.throwable}" }
            assertEquals(emptyList<String>(), logged.filter { SECRET in it })
            assertTrue(logged.toString(), logged.any { IllegalStateException::class.java.name in it })
            scope.cancel()
        }

    @Test
    fun `a read that is cancelled is no failed read, the monitor stops reading`() =
        runTest {
            ShadowLog.clear()
            val scope = failingScope()
            val source = Source(ArrayDeque(listOf({ SET_UP }, { throw CancellationException("gone") })))
            val monitor = SetupMonitor(source, scope, StandardTestDispatcher(testScheduler), config, {}, { "" })
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(2, source.count)
            assertEquals(0, source.emitted.subscriptionCount.value)
            assertEquals(emptyList<Throwable>(), failures)
            scope.cancel()
        }

    @Test
    fun `a watch that fails is logged by its class only, and the next refresh watches again`() =
        runTest {
            ShadowLog.clear()
            val source = FailingWatch(1) { IllegalStateException("cannot register at $SECRET") }
            val scope = failingScope()
            val monitor = monitor(source, scope)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(emptyList<Throwable>(), failures)
            assertEquals(SET_UP, monitor.state.value?.facts)
            monitor.refresh()
            runCurrent()
            assertEquals(2, source.watches)
            source.facts = NO_HELPER
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(NO_HELPER, monitor.state.value?.facts)
            val logged = ShadowLog.getLogs().map { "${it.msg} ${it.throwable}" }
            assertEquals(emptyList<String>(), logged.filter { SECRET in it })
            assertTrue(logged.toString(), logged.any { IllegalStateException::class.java.name in it })
            scope.cancel()
        }

    @Test
    fun `a watch that fails reads once more before any refresh, as facts may read otherwise unwatched`() =
        runTest {
            val source = LateFailingWatch(afterMs = 100)
            val scope = failingScope()
            val monitor = monitor(source, scope)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(SET_UP, monitor.state.value?.facts)
            advanceTimeBy(101)
            runCurrent()
            assertEquals(NO_HELPER, monitor.state.value?.facts)
            assertEquals(emptyList<Throwable>(), failures)
            scope.cancel()
        }

    @Test
    fun `after a watch that failed, leaving and coming back watches again`() =
        runTest {
            val source = FailingWatch(1) { IllegalStateException("cannot register") }
            val scope = failingScope()
            val monitor = monitor(source, scope)
            val watcher = backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            watcher.cancel()
            advanceTimeBy(config.keepWatchingMs + 1)
            runCurrent()
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(2, source.watches)
            source.facts = NO_HELPER
            source.emitted.emit(Unit)
            runCurrent()
            assertEquals(emptyList<Throwable>(), failures)
            assertEquals(NO_HELPER, monitor.state.value?.facts)
            scope.cancel()
        }

    @Test
    fun `a watch that is cancelled is no failed watch, a refresh does not watch again`() =
        runTest {
            val source = FailingWatch(1) { CancellationException("gone") }
            val scope = failingScope()
            val monitor = monitor(source, scope)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            monitor.refresh()
            runCurrent()
            assertEquals(1, source.watches)
            assertEquals(emptyList<Throwable>(), failures)
            scope.cancel()
        }

    @Test
    fun `the app's facts whose registration failed once register all again at the next refresh`() =
        runTest {
            var adds = 0
            val flaky =
                object : HelperLauncher.Helper by helper {
                    override fun addListener(listener: (HelperState) -> Unit): AutoCloseable =
                        if (adds++ == 0) error("helper listener failed") else helper.addListener(listener)
                }
            val scope = failingScope()
            val monitor = monitor(facts(lazyOf(flaky)), scope)
            backgroundScope.launch { monitor.state.collect {} }
            runCurrent()
            assertEquals(listOf(0, 0, 0), counts())
            monitor.refresh()
            runCurrent()
            assertEquals(listOf(1, uris.size, 1), counts())
            assertEquals(emptyList<Throwable>(), failures)
            scope.cancel()
        }
}

/** Stands for what a failure's message may hold: an address, a port. */
private const val SECRET = "192.0.2.7:37000"
private const val TIMEOUT_S = 60L
