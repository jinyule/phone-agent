package dev.phoneagent.app.setup

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executors

/**
 * The app's own wiring of the setup ([AndroidFacts.of], [SetupMonitor.of]), which SetupViewModel's
 * factory makes on the main thread: what making it opens, where its reads open the preferences, and
 * what its "copy diagnostics" holds.
 */
@RunWith(RobolectricTestRunner::class)
class SetupWiringTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(TIMEOUT_S)

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val counting = CountingContext(app)
    private val io: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun stopped() {
        scope.cancel()
        io.close()
    }

    /** The app's monitor over [context], watched until its first state, then no more. */
    private fun firstState(context: Context): SetupMonitor {
        val monitor = SetupMonitor.of(context, scope, io)
        runBlocking {
            withTimeout(HANG_MS) { monitor.state.first { it != null } }
            scope.coroutineContext.job.cancelAndJoin()
        }
        return monitor
    }

    @Test
    fun `making the app's facts and monitor opens no preferences`() {
        AndroidFacts.of(counting, SetupConfig())
        SetupMonitor.of(counting, scope)
        assertEquals(emptyList<String>(), counting.opened.toList())
    }

    @Test
    fun `the first read opens the pairing record on the monitor's io, and nothing elsewhere`() {
        firstState(counting)
        // A coroutine debug agent adds its coroutine to the thread's name.
        val opened = counting.opened.map { it.substringBefore(" @coroutine#") }
        assertTrue(opened.toString(), "builtin_adb@$IO_THREAD" in opened)
        assertEquals(emptyList<String>(), opened.filterNot { it.endsWith("@$IO_THREAD") })
    }

    @Test
    fun `copy diagnostics is the diagnostics of the state now with the app's version, and nothing more`() {
        val monitor = firstState(app)
        val state = checkNotNull(monitor.state.value)
        assertEquals(
            SetupDiagnostics.text(state.facts, state.view, SystemClock.elapsedRealtime(), versionCode(app)),
            monitor.diagnostics(),
        )
    }
}

private const val IO_THREAD = "setup-io"

/** Only ends a run that hangs: the wait returns as soon as the monitor has its first state. */
private const val HANG_MS = 120_000L

/** The whole test, longer than [HANG_MS]. */
private const val TIMEOUT_S = 180L
