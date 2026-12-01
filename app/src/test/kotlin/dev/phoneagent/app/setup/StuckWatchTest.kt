package dev.phoneagent.app.setup

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [StuckWatch] in virtual time, and what it reads and watches of the settings (design §4.3). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StuckWatchTest {
    private var listed = true
    private val service = MutableStateFlow<Any?>(null)
    private val changes = MutableSharedFlow<Unit>()
    private var stuck = 0

    private fun TestScope.watch() {
        StuckWatch({ listed }, service, changes, GRACE_MS, { stuck++ }).start(backgroundScope)
        runCurrent()
    }

    /** Lets [ms] go by, and what was due run. */
    private fun TestScope.after(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `listed and not bound for the grace from the start, it is stuck, once`() =
        runTest {
            watch()
            after(GRACE_MS - 1)
            assertEquals(0, stuck)
            after(1)
            assertEquals(1, stuck)
            after(GRACE_MS * 2)
            assertEquals(1, stuck)
        }

    @Test
    fun `bound within the grace, it is not stuck`() =
        runTest {
            watch()
            after(GRACE_MS / 2)
            service.value = Any()
            after(GRACE_MS * 2)
            assertEquals(0, stuck)
        }

    @Test
    fun `a change of the settings starts the grace over`() =
        runTest {
            watch()
            after(GRACE_MS - 1)
            changes.emit(Unit)
            after(GRACE_MS - 1)
            assertEquals(0, stuck)
            after(1)
            assertEquals(1, stuck)
        }

    @Test
    fun `not listed when the grace ends, it is not stuck`() =
        runTest {
            watch()
            after(GRACE_MS - 1)
            listed = false
            after(GRACE_MS)
            assertEquals(0, stuck)
        }

    @Test
    fun `bound and then not, it is stuck again after the grace`() =
        runTest {
            service.value = Any()
            watch()
            after(GRACE_MS * 2)
            service.value = null
            after(GRACE_MS - 1)
            assertEquals(0, stuck)
            after(1)
            assertEquals(1, stuck)
        }

    @Test
    fun `the service counts while listed, whatever accessibility_enabled says`() {
        val ours = "$PACKAGE/$CLASS"

        fun listed(
            list: String?,
            enabled: String?,
        ): Boolean {
            val settings = MapSecureSettings()
            list?.let { settings.values[Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES] = it }
            enabled?.let { settings.values[Settings.Secure.ACCESSIBILITY_ENABLED] = it }
            return serviceListed(settings, PACKAGE, CLASS)
        }
        assertRows(
            listOf(
                Triple("listed, on", listed("a/.A:$ours", "1"), true),
                // The system clears it while no service is bound: ours crashed, the user chose nothing.
                Triple("listed, off", listed(ours, "0"), true),
                Triple("listed, unset", listed(ours, null), true),
                Triple("another, on", listed("a/.A", "1"), false),
                Triple("none, on", listed(null, "1"), false),
            ),
        )
    }

    @Test
    fun `listed, with accessibility_enabled cleared by the system, and not bound for the grace, it is stuck`() =
        runTest {
            val settings = MapSecureSettings()
            settings.values[Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES] = "$PACKAGE/$CLASS"
            settings.values[Settings.Secure.ACCESSIBILITY_ENABLED] = "0"
            StuckWatch({ serviceListed(settings, PACKAGE, CLASS) }, service, changes, GRACE_MS, { stuck++ })
                .start(backgroundScope)
            runCurrent()
            after(GRACE_MS)
            assertEquals(1, stuck)
        }

    @Test
    fun `a change of either accessibility setting is reported while collected`() =
        runTest {
            val resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver
            val seen = mutableListOf<Unit>()
            val watching = backgroundScope.launch { accessibilityChanges(resolver).collect { seen += it } }
            runCurrent()
            for (name in listOf(
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                Settings.Secure.ACCESSIBILITY_ENABLED,
            )) {
                resolver.notifyChange(Settings.Secure.getUriFor(name), null)
                runCurrent()
            }
            watching.cancel()
            runCurrent()
            resolver.notifyChange(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED), null)
            runCurrent()
            assertEquals(2, seen.size)
        }

    private companion object {
        const val GRACE_MS = 5_000L
        const val PACKAGE = "dev.phoneagent.test"
        const val CLASS = "dev.phoneagent.test.Agent"
    }
}
