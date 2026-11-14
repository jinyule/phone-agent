package dev.phoneagent.privileged.cap

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.privileged.ArrivalKeys
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/**
 * The watch's own thread: work that fails there is logged, and the watch keeps going. And the last
 * look `arrivals` takes, up to [GRACE_MS] after the window closed.
 */
@RunWith(RobolectricTestRunner::class)
class MainScreenWatchTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val bridge = FakeBridge(context)
    private val home = ComponentName("com.android.launcher3", "com.android.launcher3.Home")
    private val shop = ComponentName("com.example.shop", "com.example.shop.Main")
    private lateinit var watch: MainScreenWatch
    private lateinit var looper: Looper
    private var now = 0L

    private fun start(clock: () -> Long = SystemClock::uptimeMillis) {
        val before = ShadowLooper.getAllLoopers().toSet()
        watch = MainScreenWatch(bridge, TaskTable(bridge), clock = clock)
        looper = (ShadowLooper.getAllLoopers() - before).single { it.thread.name == "phoneagent-main-watch" }
        bridge.atm.tasks += CapabilityHarness.task(1, TaskRow.MAIN_DISPLAY, home)
        watch.watch(WINDOW_MS)
        shadowOf(looper).idle()
    }

    private fun advance(ms: Long) {
        shadowOf(looper).idleFor(Duration.ofMillis(ms))
    }

    private fun shopArrives() {
        bridge.atm.tasks.add(0, CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, shop))
    }

    @After
    fun close() {
        watch.close()
    }

    @Test
    fun aPollThatFailsDoesNotEndThePolling() {
        start()
        bridge.atm.tornReads = 1
        advance(POLL_MS)
        assertEquals("the failing poll read the list", 0, bridge.atm.tornReads)
        shopArrives()
        advance(POLL_MS)
        assertEquals(setOf(2), watch.spilled())
    }

    @Test
    fun aSignalWhoseScanFailsDoesNotEndTheWatch() {
        bridge.atm.acceptsListener = true
        start()
        val listener = checkNotNull(bridge.atm.listener) { "the listener was registered" }
        bridge.atm.tornReads = 1
        signal(listener)
        advance(COALESCE_MS)
        assertEquals("the failing scan read the list", 0, bridge.atm.tornReads)
        shopArrives()
        signal(listener)
        advance(COALESCE_MS)
        assertEquals(setOf(2), watch.spilled())
        assertTrue(watch.start())
    }

    /**
     * The window opens at 0 and closes at [WINDOW_MS]. The listener is registered, so nothing is
     * polled, and no signal is sent: what is recorded is what the last look saw.
     */
    private fun lastLookAt(at: Long): Pair<List<Int>, List<Long>> {
        bridge.atm.acceptsListener = true
        start(clock = { now })
        shopArrives()
        now = at
        val arrivals = watch.arrivals(0)
        return checkNotNull(arrivals.getIntArray(ArrivalKeys.TASK)).toList() to
            checkNotNull(arrivals.getLongArray(ArrivalKeys.AT)).toList()
    }

    @Test
    fun theLastLookRecordsAChangeInsideTheWindow() {
        assertEquals(listOf(2) to listOf(4_000L), lastLookAt(4_000))
    }

    @Test
    fun theLastLookRecordsAChangeInTheLastSecondsOfTheWindow() {
        assertEquals(listOf(2) to listOf(WINDOW_MS - 1_000L), lastLookAt(WINDOW_MS - 1_000L))
    }

    @Test
    fun theLastLookStillRecordsJustBeforeTheGraceRunsOut() {
        val at = WINDOW_MS + GRACE_MS - 1
        assertEquals(listOf(2) to listOf(at), lastLookAt(at))
    }

    @Test
    fun eachArrivalNamesItsTopAndItsBasePackage() {
        bridge.atm.acceptsListener = true
        start(clock = { now })
        val grant = ComponentName("com.google.android.permissioncontroller", "com.android.permissioncontroller.Grant")
        bridge.atm.tasks.add(0, CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, grant, base = shop))
        now = 1_000
        val arrivals = watch.arrivals(0)
        assertEquals(listOf(grant.packageName), arrivals.getStringArray(ArrivalKeys.PACKAGE)?.toList())
        assertEquals(listOf(shop.packageName), arrivals.getStringArray(ArrivalKeys.BASE_PACKAGE)?.toList())
    }

    @Test
    fun noLastLookOnceTheGraceIsOver() {
        assertEquals(emptyList<Int>() to emptyList<Long>(), lastLookAt(WINDOW_MS + GRACE_MS))
    }

    /** What the system does when a task moves: one `ITaskStackListener` call. */
    private fun signal(listener: Any) {
        listener.javaClass.getMethod("onTaskStackChanged").invoke(listener)
    }

    private companion object {
        const val WINDOW_MS = 10_000
        const val POLL_MS = 100L
        const val COALESCE_MS = 30L
        const val GRACE_MS = 2_000L
    }
}
