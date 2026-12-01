package dev.phoneagent.privileged.cap

import android.app.ActivityManager
import android.app.TaskInfo
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import dev.phoneagent.privileged.ArrivalKeys
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
    private val mail = ComponentName("com.example.mail", "com.example.mail.Inbox")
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
    fun twoPagesOfOneTaskInOneMillisecondHaveTheirOwnNumbers() {
        // Codex's C r2 S1 cell: two page changes of the shop's task in one millisecond, read by two
        // calls, are alike in every array the app reads but ACTIVITY, which it does not; the
        // number tells them apart.
        bridge.atm.acceptsListener = true
        start(clock = { now })
        shopArrives()
        now = 1_000
        watch.arrivals(0)
        bridge.atm.tasks[0] =
            CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, ComponentName(shop.packageName, "PageTwo"))
        now = 1_100
        watch.arrivals(0)
        bridge.atm.tasks[0] =
            CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, ComponentName(shop.packageName, "PageThree"))

        val reply = watch.arrivals(0)

        val alike =
            listOf(
                checkNotNull(reply.getIntArray(ArrivalKeys.TASK)).toList(),
                checkNotNull(reply.getStringArray(ArrivalKeys.PACKAGE)).toList(),
                checkNotNull(reply.getStringArray(ArrivalKeys.BASE_PACKAGE)).toList(),
                checkNotNull(reply.getIntArray(ArrivalKeys.USER)).toList(),
                checkNotNull(reply.getLongArray(ArrivalKeys.AT)).toList(),
                checkNotNull(reply.getIntArray(ArrivalKeys.FROM)).toList(),
                checkNotNull(reply.getBooleanArray(ArrivalKeys.SAME_TASK)).toList(),
                checkNotNull(reply.getBooleanArray(ArrivalKeys.STANDARD)).toList(),
                checkNotNull(reply.getIntArray(ArrivalKeys.NOW)).toList(),
            )
        alike.forEach { values -> assertEquals("the second and third entries alike: $values", values[1], values[2]) }
        assertEquals(listOf(0L, 1L, 2L), reply.getLongArray(ArrivalKeys.SEQ)?.toList())
    }

    @Test
    fun anArrivalKeepsItsNumberInAReplyThatLeavesEarlierOnesOut() {
        // A reply since a later time leaves the first arrival out; the others keep their numbers, so
        // the app tells arrivals apart across replies, not by where they are in one.
        bridge.atm.acceptsListener = true
        start(clock = { now })
        shopArrives()
        now = 1_000
        watch.arrivals(0)
        bridge.atm.tasks[0] =
            CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, ComponentName(shop.packageName, "PageTwo"))
        now = 2_000
        watch.arrivals(0)
        bridge.atm.tasks[0] =
            CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, ComponentName(shop.packageName, "PageThree"))
        now = 3_000

        val later = watch.arrivals(2_000)
        val all = watch.arrivals(0)

        assertEquals(listOf(2_000L, 3_000L), later.getLongArray(ArrivalKeys.AT)?.toList())
        assertEquals(listOf(1L, 2L), later.getLongArray(ArrivalKeys.SEQ)?.toList())
        assertEquals(listOf(0L, 1L, 2L), all.getLongArray(ArrivalKeys.SEQ)?.toList())
    }

    /** Task 3, of [mail], in user 10 and no ordinary page, with [top] on top, on [display]. */
    private fun mailTask(
        display: Int,
        top: ComponentName,
    ): ActivityManager.RunningTaskInfo =
        CapabilityHarness.task(3, display, top, base = mail).apply {
            TaskInfo::class.java.getField("userId").set(this, 10)
            TaskInfo::class.java.getField("topActivityType").set(this, ACTIVITY_TYPE_RECENTS)
        }

    @Test
    fun eachArrivalNamesItsTopAndItsBasePackage() {
        // Three arrivals of two tasks, each field different between the first and the last: every
        // parallel array is read at the same index.
        bridge.atm.acceptsListener = true
        bridge.atm.tasks += mailTask(AGENT_DISPLAY, mail)
        start(clock = { now })
        val grant = ComponentName("com.google.android.permissioncontroller", "com.android.permissioncontroller.Grant")
        val tab = ComponentName("com.android.chrome", "org.chromium.chrome.browser.customtabs.CustomTabActivity")
        bridge.atm.tasks.add(0, CapabilityHarness.task(2, TaskRow.MAIN_DISPLAY, grant, base = shop))
        now = 1_000
        watch.arrivals(0)
        // Task 3 comes from the agent display, a custom tab on top; task 2 goes to another display.
        bridge.atm.tasks.clear()
        bridge.atm.tasks += mailTask(TaskRow.MAIN_DISPLAY, tab)
        bridge.atm.tasks += CapabilityHarness.task(2, 12, grant, base = shop)
        bridge.atm.tasks += CapabilityHarness.task(1, TaskRow.MAIN_DISPLAY, home)
        now = 2_000
        watch.arrivals(0)
        // The tab closes: the same task with its own page on top.
        bridge.atm.tasks[0] = mailTask(TaskRow.MAIN_DISPLAY, mail)
        now = 3_000

        val arrivals = watch.arrivals(0)

        assertEquals(listOf(2, 3, 3), arrivals.getIntArray(ArrivalKeys.TASK)?.toList())
        val packages = listOf(grant.packageName, tab.packageName, mail.packageName)
        assertEquals(packages, arrivals.getStringArray(ArrivalKeys.PACKAGE)?.toList())
        val bases = listOf(shop.packageName, mail.packageName, mail.packageName)
        assertEquals(bases, arrivals.getStringArray(ArrivalKeys.BASE_PACKAGE)?.toList())
        val activities = listOf(grant.className, tab.className, mail.className)
        assertEquals(activities, arrivals.getStringArray(ArrivalKeys.ACTIVITY)?.toList())
        assertEquals(listOf(0, 10, 10), arrivals.getIntArray(ArrivalKeys.USER)?.toList())
        assertEquals(listOf(1_000L, 2_000L, 3_000L), arrivals.getLongArray(ArrivalKeys.AT)?.toList())
        val from = listOf(ArrivalKeys.FROM_NEW, AGENT_DISPLAY, TaskRow.MAIN_DISPLAY)
        assertEquals(from, arrivals.getIntArray(ArrivalKeys.FROM)?.toList())
        assertEquals(listOf(false, false, true), arrivals.getBooleanArray(ArrivalKeys.SAME_TASK)?.toList())
        assertEquals(listOf(true, false, false), arrivals.getBooleanArray(ArrivalKeys.STANDARD)?.toList())
        assertEquals(listOf(0L, 1L, 2L), arrivals.getLongArray(ArrivalKeys.SEQ)?.toList())
        assertEquals(listOf(12, 0, 0), arrivals.getIntArray(ArrivalKeys.NOW)?.toList())
    }

    @Test
    fun noLastLookOnceTheGraceIsOver() {
        assertEquals(emptyList<Int>() to emptyList<Long>(), lastLookAt(WINDOW_MS + GRACE_MS))
    }

    /**
     * Task 2 (shop) comes up at 1000 and is recorded; then it is on [display] (none: closed), and
     * the app asks at [at]: the NOW answered for task 2.
     */
    private fun shopMovedThenAskedAt(
        display: Int?,
        at: Long,
    ): Int {
        bridge.atm.acceptsListener = true
        start(clock = { now })
        shopArrives()
        now = 1_000
        watch.arrivals(0)
        bridge.atm.tasks.clear()
        bridge.atm.tasks += CapabilityHarness.task(1, TaskRow.MAIN_DISPLAY, home)
        if (display != null) bridge.atm.tasks += CapabilityHarness.task(2, display, shop)
        now = at
        val reply = watch.arrivals(0)
        val tasks = checkNotNull(reply.getIntArray(ArrivalKeys.TASK)).toList()
        return checkNotNull(reply.getIntArray(ArrivalKeys.NOW))[tasks.indexOf(2)]
    }

    @Test
    fun anArrivalIsWhereItsTaskIsJustBeforeTheGraceRunsOut() {
        assertEquals(AGENT_DISPLAY, shopMovedThenAskedAt(AGENT_DISPLAY, WINDOW_MS + GRACE_MS - 1))
    }

    @Test
    fun anArrivalIsWhereItsTaskIsOnceTheGraceIsOver() {
        assertEquals(AGENT_DISPLAY, shopMovedThenAskedAt(AGENT_DISPLAY, WINDOW_MS + GRACE_MS))
    }

    @Test
    fun anArrivalIsWhereItsTaskIsLongAfterTheWindow() {
        assertEquals(EXTERNAL_DISPLAY, shopMovedThenAskedAt(EXTERNAL_DISPLAY, 20_000))
    }

    @Test
    fun anArrivalWhoseTaskClosedIsNowhereLongAfterTheWindow() {
        assertEquals(-1, shopMovedThenAskedAt(null, 20_000))
    }

    @Test
    fun whatComesUpOnceTheGraceIsOverIsNoArrival() {
        bridge.atm.acceptsListener = true
        start(clock = { now })
        now = WINDOW_MS + GRACE_MS + 1_000
        shopArrives()

        val arrivals = watch.arrivals(0)

        assertEquals(emptyList<Int>(), checkNotNull(arrivals.getIntArray(ArrivalKeys.TASK)).toList())
        assertEquals(emptySet<Int>(), watch.spilled())
    }

    /** Task 2 comes up at 1000 and is recorded; 20 s in, [unreadable] makes the task list unreadable. */
    private fun shopAskedAfterTheGraceWith(unreadable: () -> Unit): () -> Bundle {
        bridge.atm.acceptsListener = true
        start(clock = { now })
        shopArrives()
        now = 1_000
        watch.arrivals(0)
        now = 20_000
        unreadable()
        return { watch.arrivals(0) }
    }

    @Test
    fun aTaskListTornAfterTheGraceAnswersNothingRatherThanWhereTasksWere() {
        val ask = shopAskedAfterTheGraceWith { bridge.atm.tornReads = 1 }

        assertThrows(IllegalStateException::class.java) { ask() }
    }

    @Test
    fun aTaskListUnavailableAfterTheGraceAnswersEveryTaskGone() {
        val ask = shopAskedAfterTheGraceWith { bridge.activityTaskManagerOverride = Any() }

        assertEquals(listOf(-1), checkNotNull(ask().getIntArray(ArrivalKeys.NOW)).toList())
    }

    /** What the system does when a task moves: one `ITaskStackListener` call. */
    private fun signal(listener: Any) {
        listener.javaClass.getMethod("onTaskStackChanged").invoke(listener)
    }

    /**
     * A clock that holds the thread named [thread] once it has read the time ([stamp]), until
     * [release]; every other thread reads [now]. Every wait is bounded.
     */
    private inner class StalledRead(
        thread: String = SCAN_THREAD,
        stamp: Long = SCAN_STAMP,
    ) {
        val read = CountDownLatch(1)
        private val released = CountDownLatch(1)

        val clock: () -> Long = {
            if (Thread.currentThread().name == thread) {
                read.countDown()
                check(released.await(WAIT_S, TimeUnit.SECONDS)) { "the stalled read was never released" }
                stamp
            } else {
                now
            }
        }

        fun release() = released.countDown()
    }

    /** The watch thread's scan, run on a thread named [SCAN_THREAD]; what it throws goes to [failure]. */
    private fun scanThread(failure: AtomicReference<Throwable?>): Thread {
        val scan = MainScreenWatch::class.java.getDeclaredMethod("scan").apply { isAccessible = true }
        return Thread({
            try {
                scan.invoke(watch)
            } catch (thrown: ReflectiveOperationException) {
                // A scan that throws past its own error boundary is a failure of the test.
                failure.set(thrown)
            }
        }, SCAN_THREAD)
    }

    @Test(timeout = 30_000)
    fun aWatchWaitsForAScanThatHasReadTheClockToRecord() {
        bridge.atm.acceptsListener = true
        val stall = StalledRead()
        start(clock = stall.clock)
        val failure = AtomicReference<Throwable?>()
        val scan = scanThread(failure)
        val opened = CountDownLatch(1)
        val opener =
            Thread({
                watch.watch(WINDOW_MS)
                opened.countDown()
            }, "opener")
        val openedDuringTheScan: Boolean
        try {
            scan.start()
            assertTrue("the scan read the clock", stall.read.await(WAIT_S, TimeUnit.SECONDS))
            now = 1_000
            opener.start()
            openedDuringTheScan = opened.await(STALL_MS, TimeUnit.MILLISECONDS)
        } finally {
            stall.release()
            scan.join(JOIN_MS)
            opener.join(JOIN_MS)
        }
        assertFalse("both threads ended", scan.isAlive || opener.isAlive)
        assertNull(failure.get())
        assertFalse("a watch went ahead of a scan that had read the clock", openedDuringTheScan)
    }

    @Test(timeout = 30_000)
    fun aStampTakenBeforeAWatchIsRecordedBeforeTheWatchLooks() {
        bridge.atm.acceptsListener = true
        val stall = StalledRead()
        start(clock = stall.clock)
        val failure = AtomicReference<Throwable?>()
        val scan = scanThread(failure)
        val top = AtomicInteger(UNANSWERED)
        val opener = Thread({ top.set(watch.watch(WINDOW_MS)) }, "opener")
        try {
            scan.start()
            assertTrue("the scan read the clock", stall.read.await(WAIT_S, TimeUnit.SECONDS))
            now = 1_000
            opener.start()
            opener.join(STALL_MS)
            shopArrives()
        } finally {
            stall.release()
            scan.join(JOIN_MS)
            opener.join(JOIN_MS)
        }
        assertFalse("both threads ended", scan.isAlive || opener.isAlive)
        assertNull(failure.get())
        // The shop was recorded with the scan's earlier stamp, so the watch at 1000 must already see
        // it on top: an arrival stamped before a watch is never recorded after that watch looked.
        assertEquals("the task on top as the watch looked", 2, top.get())
        val all = watch.arrivals(0)
        assertEquals(listOf(2), checkNotNull(all.getIntArray(ArrivalKeys.TASK)).toList())
        assertEquals(listOf(SCAN_STAMP), checkNotNull(all.getLongArray(ArrivalKeys.AT)).toList())
        assertEquals(emptyList<Int>(), checkNotNull(watch.arrivals(1_000).getIntArray(ArrivalKeys.TASK)).toList())
    }

    @Test(timeout = 30_000)
    fun aStampTakenAfterAWatchReadTheClockIsRecordedAfterTheWatchLooks() {
        bridge.atm.acceptsListener = true
        val stall = StalledRead(OPENER_THREAD, WATCH_STAMP)
        start(clock = stall.clock)
        val failure = AtomicReference<Throwable?>()
        val scan = scanThread(failure)
        val top = AtomicInteger(UNANSWERED)
        val opener = Thread({ top.set(watch.watch(WINDOW_MS)) }, OPENER_THREAD)
        try {
            opener.start()
            assertTrue("the watch read the clock", stall.read.await(WAIT_S, TimeUnit.SECONDS))
            now = WATCH_STAMP + 1
            shopArrives()
            scan.start()
            scan.join(STALL_MS)
        } finally {
            stall.release()
            opener.join(JOIN_MS)
            scan.join(JOIN_MS)
        }
        assertFalse("both threads ended", scan.isAlive || opener.isAlive)
        assertNull(failure.get())
        // The watch read 1000 and then the shop came up: the watch sees it as it looks, so it is
        // stamped with the watch's time. A scan stamped after the watch must not record it before
        // the watch looked, which would put an arrival after the watch's time below its top.
        assertEquals("the task on top as the watch looked", 2, top.get())
        val all = watch.arrivals(0)
        assertEquals(listOf(2), checkNotNull(all.getIntArray(ArrivalKeys.TASK)).toList())
        assertEquals(listOf(WATCH_STAMP), checkNotNull(all.getLongArray(ArrivalKeys.AT)).toList())
    }

    private companion object {
        const val WINDOW_MS = 10_000
        const val POLL_MS = 100L
        const val COALESCE_MS = 30L
        const val GRACE_MS = 2_000L
        const val AGENT_DISPLAY = 11
        const val EXTERNAL_DISPLAY = 5
        const val ACTIVITY_TYPE_RECENTS = 3
        const val SCAN_THREAD = "main-watch-stalled-scan"
        const val SCAN_STAMP = 999L
        const val OPENER_THREAD = "main-watch-stalled-opener"
        const val WATCH_STAMP = 1_000L
        const val UNANSWERED = -2
        const val WAIT_S = 5L
        const val STALL_MS = 500L
        const val JOIN_MS = 5_000L
    }
}
