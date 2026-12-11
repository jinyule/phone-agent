package dev.phoneagent.privileged.cap

import android.app.TaskInfo
import android.content.ComponentName
import android.os.Handler
import android.os.HandlerThread
import dev.phoneagent.privileged.helper.HelperLifecycle
import dev.phoneagent.privileged.helper.LifecycleDriver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Where a task was seen, when the helper reads the task list on one thread while it moves a task
 * or releases a display on another (or within the same call, as the list is being taken): a read
 * in flight does not make the agent's task the user's, nor the user's task the agent's. Each wait
 * is bounded, and so is each test as a whole, so a test that goes wrong fails instead of hanging;
 * what a thread of a test throws fails that test.
 */
@RunWith(RobolectricTestRunner::class)
class TaskReturnRaceTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(TOTAL_S)

    private val helper by lazy { CapabilityHarness(stateDir = folder.root) }
    private val atm get() = helper.bridge.atm

    @After
    fun close() {
        helper.close()
        assertEquals("nothing reached the native boundary", emptyList<RuntimeException>(), helper.wire.uncaught)
    }

    /** One read of the task list, as any capability makes. */
    private fun read() {
        helper.core.topTask(TaskRow.MAIN_DISPLAY)
    }

    /** The system moving [taskId] to [displayId] on its own, as an app's start does. */
    private fun systemMoves(
        taskId: Int,
        displayId: Int,
    ) {
        atm.tasks.filter { it.taskId == taskId }.forEach {
            TaskInfo::class.java.getField("displayId").setInt(it, displayId)
        }
    }

    /**
     * [body] on a thread of its own named [name], beside the test. What [body] throws is kept and
     * rethrown on the test's thread by [finish], so it fails the test.
     */
    private class Peer(
        name: String,
        body: () -> Unit,
    ) {
        private val outcome = AtomicReference<Result<Unit>?>()
        private val thread = Thread({ outcome.set(runCatching(body)) }, name)

        val isCurrent: Boolean get() = Thread.currentThread() === thread

        fun start() = thread.start()

        /** Waits for the thread, at most [WAIT_S] seconds; how it ended is checked by [finish]. */
        fun join() = thread.join(TimeUnit.SECONDS.toMillis(WAIT_S))

        /** Checks that the thread finished, and rethrows what [body] threw. */
        fun finish() {
            join()
            assertFalse("${thread.name} finished", thread.isAlive)
            val ended = checkNotNull(outcome.get()) { "${thread.name} was never started" }
            ended.getOrThrow()
        }
    }

    /**
     * Runs [test] beside [peer], which waits on [gate]. Whether [test] passes or fails, [gate] is then
     * opened and [peer] joined, so neither side is left waiting for the other; once [test] passed,
     * [peer] must have finished, and what it threw fails the test.
     */
    private fun beside(
        peer: Peer,
        gate: CountDownLatch,
        test: () -> Unit,
    ) {
        try {
            test()
        } finally {
            gate.countDown()
            peer.join()
        }
        peer.finish()
    }

    @Test
    fun aReadTakenBeforeATakeBackDoesNotMakeTheAgentsTaskTheUsersAgain() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        val listTaken = CountDownLatch(1)
        val takenBack = CountDownLatch(1)
        val waited = Collections.synchronizedList(mutableListOf<Boolean>())
        val reader = Peer("reader") { helper.capabilities.tasks.topTask(TaskRow.MAIN_DISPLAY) }
        atm.afterRead = {
            if (reader.isCurrent) {
                listTaken.countDown()
                waited += takenBack.await(WAIT_S, TimeUnit.SECONDS)
            }
        }
        beside(reader, takenBack) {
            reader.start()
            assertTrue("the reader took its list", listTaken.await(WAIT_S, TimeUnit.SECONDS))
            // The reader has its own copy of the list, as a parcel is on a device; the system's goes on.
            atm.tasks[0] = CapabilityHarness.task(AGENTS, TaskRow.MAIN_DISPLAY, NEWS)
            assertTrue("taken back", helper.core.moveTask(AGENTS, display))
            takenBack.countDown()
        }
        assertEquals("the reader went on after the take-back", listOf(true), waited)
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals("the agent's own task is not the user's", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun aReadBegunWhileATakeBackMovesTheTaskDoesNotMakeItTheUsersAgain() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        val listTaken = CountDownLatch(1)
        val takenBack = CountDownLatch(1)
        val waited = Collections.synchronizedList(mutableListOf<Boolean>())
        val reader = Peer("reader") { helper.capabilities.tasks.topTask(TaskRow.MAIN_DISPLAY) }
        atm.afterRead = {
            if (reader.isCurrent) {
                listTaken.countDown()
                waited += takenBack.await(WAIT_S, TimeUnit.SECONDS)
            }
        }
        // The reader takes its list after the take-back has read its own, before the task moves.
        atm.onMove = { taskId, displayId ->
            if (taskId == AGENTS && displayId == display) {
                atm.onMove = { _, _ -> }
                reader.start()
                assertTrue("the reader took its list", listTaken.await(WAIT_S, TimeUnit.SECONDS))
                // The reader has its own copy of the list, as a parcel is on a device.
                atm.tasks[0] = CapabilityHarness.task(AGENTS, TaskRow.MAIN_DISPLAY, NEWS)
            }
        }
        beside(reader, takenBack) {
            assertTrue("taken back", helper.core.moveTask(AGENTS, display))
            takenBack.countDown()
        }
        assertEquals("the reader went on after the take-back", listOf(true), waited)
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals("the agent's own task is not the user's", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun aTaskTakenBackIsTheUsersAgainOnceALaterReadSeesItElsewhere() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        assertTrue("taken back", helper.core.moveTask(AGENTS, display))
        systemMoves(AGENTS, TaskRow.MAIN_DISPLAY)
        read()
        systemMoves(AGENTS, display)
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals(listOf(AGENTS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aUsersTaskMovedOffADisplayReleasedMeanwhileStaysTheUsers() {
        val from = helper.display()
        val to = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, from)
        atm.onMove = { taskId, displayId ->
            if (taskId == USERS && displayId == to) {
                atm.onMove = { _, _ -> }
                helper.capabilities.displays.releaseDisplay(from)
            }
        }
        assertTrue(helper.core.moveTask(USERS, to))
        assertEquals("the display it came from is gone", listOf(from), helper.releaseAttempts)
        atm.moved.clear()

        helper.core.releaseDisplay(to)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aUsersTaskWhoseDisplayIsReleasedAsTheListIsTakenStaysTheUsers() {
        val from = helper.display()
        val between = helper.display()
        val to = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, from)
        var movedMeanwhile = false
        // Once the move's read has its list, showing the task on the first display, the task goes to
        // another one and the first is released, all before that read is done.
        atm.afterRead = {
            atm.afterRead = {}
            // The read in flight has its own copy of the list, as a parcel is on a device.
            atm.tasks[0] = CapabilityHarness.task(USERS, from, CLOCK)
            movedMeanwhile = helper.core.moveTask(USERS, between)
            helper.core.releaseDisplay(from)
        }
        assertTrue(helper.core.moveTask(USERS, to))
        assertTrue("moved to another display while the list was taken", movedMeanwhile)
        assertEquals(listOf(USERS to between, USERS to to), atm.moved)
        assertEquals("the display it came from is gone", listOf(from), helper.releaseAttempts)
        atm.moved.clear()

        helper.core.releaseDisplay(to)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aUsersTaskOnADisplayMadeAsTheListIsTakenStaysTheUsers() {
        val to = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        var made = -1
        // Once the move's read has its list, a new display is made and the system puts the task on
        // it, before that read is done; the read shows the task there.
        atm.afterRead = {
            atm.afterRead = {}
            made = helper.display()
            systemMoves(USERS, made)
        }
        assertTrue(helper.core.moveTask(USERS, to))
        assertTrue("a new display: $made", made >= 0)
        assertEquals(listOf(USERS to to), atm.moved)
        atm.moved.clear()

        helper.core.releaseDisplay(to)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aReadBegunBeforeAReleaseAllRecordsNothingForTheDisplaysAfterIt() {
        val first = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, first, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        var takenBack = false
        var handedOutAgain = false
        var summary = ""
        var next = -1
        // While a read that has its list (the task on the main screen) is not done: the task is taken
        // back and handed out again, every display is released, a new one is made, and the system
        // moves the task onto it with no read in between.
        atm.afterRead = {
            atm.afterRead = {}
            // The read in flight has its own copy of the list, as a parcel is on a device.
            atm.tasks[0] = CapabilityHarness.task(AGENTS, TaskRow.MAIN_DISPLAY, NEWS)
            takenBack = helper.core.moveTask(AGENTS, first)
            handedOutAgain = helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY)
            summary = helper.capabilities.releaseAll()
            next = helper.display()
            systemMoves(AGENTS, next)
        }
        read()
        assertTrue("taken back", takenBack)
        assertTrue("handed out again", handedOutAgain)
        assertTrue(summary, "displays released 1" in summary)
        assertTrue("a new display: $next", next >= 0)
        assertEquals(listOf(first), helper.releaseAttempts)
        atm.moved.clear()

        helper.core.releaseDisplay(next)

        assertEquals("no read since the releaseAll saw it elsewhere", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun aReadDuringAReleaseThatFailsDoesNotMakeTheAgentsTaskTheUsers() {
        readDuringAFailedRelease { display -> helper.capabilities.displays.releaseDisplay(display) }
    }

    @Test
    fun aReadDuringAReleaseAllThatFailsDoesNotMakeTheAgentsTaskTheUsers() {
        readDuringAFailedRelease { helper.capabilities.releaseAll() }
    }

    /**
     * Reads the task list while [release], on its own thread, releases the display the agent's task
     * is on and fails; then checks that the next releaseAll leaves that task with its display.
     */
    private fun readDuringAFailedRelease(release: (display: Int) -> Unit) {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        val releasing = CountDownLatch(1)
        val readDone = CountDownLatch(1)
        val waited = Collections.synchronizedList(mutableListOf<Boolean>())
        helper.releaseFails = true
        helper.onRelease = {
            releasing.countDown()
            waited += readDone.await(WAIT_S, TimeUnit.SECONDS)
        }
        val releaser = Peer("releaser") { release(display) }
        beside(releaser, readDone) {
            releaser.start()
            assertTrue("the release began", releasing.await(WAIT_S, TimeUnit.SECONDS))
            read()
            readDone.countDown()
        }
        assertEquals("the release went on after the read", listOf(true), waited)
        assertEquals("its release failed, so it waits for cleanup", listOf(display), helper.releaseAttempts)
        helper.onRelease = {}
        helper.releaseFails = false

        val summary = helper.capabilities.releaseAll()

        assertEquals("the agent's own task is not the user's", emptyList<Pair<Int, Int>>(), atm.moved)
        assertTrue(summary, "tasks returned to the main screen 0, failed 0, displays released 1" in summary)
    }

    @Test
    fun aShutdownDuringAReleaseReturnsTheUsersTaskBeforeTheHelperExits() {
        shutdownDuring(Hold.AFTER_READ) { display -> helper.core.releaseDisplay(display) }
    }

    @Test
    fun aShutdownDuringAReleaseAllReturnsTheUsersTaskBeforeTheHelperExits() {
        shutdownDuring(Hold.AFTER_READ) { helper.core.releaseAll() }
    }

    @Test
    fun aShutdownDuringAReleaseThatCouldNotReadTheListReturnsTheUsersTaskBeforeTheHelperExits() {
        shutdownDuring(Hold.IN_RELEASE) { display -> helper.core.releaseDisplay(display) }
    }

    @Test
    fun aShutdownDuringAReleaseAllThatCouldNotReadTheListReturnsTheUsersTaskBeforeTheHelperExits() {
        shutdownDuring(Hold.IN_RELEASE) { helper.core.releaseAll() }
    }

    /** Where [shutdownDuring] holds the release it runs beside. */
    private enum class Hold {
        /** It has read the task list and moved nothing yet. */
        AFTER_READ,

        /** Its read of the task list failed, so it moved nothing, and the display's release is under way. */
        IN_RELEASE,
    }

    /**
     * [release], on its own thread as on a Binder thread, is held at [hold] on the display the user's
     * task is on when the app asks the helper to shut down; the lifecycle then runs as in the helper
     * (its last releaseAll, then the exit). When the exit comes, which ends the process and destroys
     * the display with whatever is on it, the user's task must already be back on the main screen.
     */
    private fun shutdownDuring(
        hold: Hold,
        release: (display: Int) -> Unit,
    ) {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        val isHeld = CountDownLatch(1)
        val shutDown = CountDownLatch(1)
        val exited = CountDownLatch(1)
        val waited = Collections.synchronizedList(mutableListOf<Boolean>())
        val atExit = AtomicReference<Pair<Int, List<Int>>?>()
        // The lifecycle runs on a thread of its own, as in the helper; shutdown() only posts to it.
        val lifecycleThread = HandlerThread("lifecycle").apply { start() }
        val host =
            lifecycleHost {
                atExit.set(taskDisplay(USERS) to helper.releaseAttempts.toList())
                exited.countDown()
            }
        val driver = LifecycleDriver(HelperLifecycle(NONCE, GRACE_MS, CHECK_MS), Handler(lifecycleThread.looper), host)
        helper.onShutdown = { driver.post(HelperLifecycle.Event.ShutdownRequested) }
        val releaser = Peer("releaser") { release(display) }
        val held = {
            isHeld.countDown()
            waited += shutDown.await(WAIT_S, TimeUnit.SECONDS)
        }
        when (hold) {
            Hold.AFTER_READ -> {
                atm.afterRead = {
                    if (releaser.isCurrent) {
                        // The releaser has its own copy of the list, as a parcel is on a device; the system's goes on.
                        atm.tasks[0] = CapabilityHarness.task(USERS, display, CLOCK)
                        held()
                    }
                }
            }

            Hold.IN_RELEASE -> {
                atm.tornReads = 1
                helper.onRelease = { if (releaser.isCurrent) held() }
            }
        }
        try {
            beside(releaser, shutDown) {
                releaser.start()
                assertTrue("the release is held", isHeld.await(WAIT_S, TimeUnit.SECONDS))
                helper.core.shutdown()
                assertTrue("the helper exited", exited.await(WAIT_S, TimeUnit.SECONDS))
                assertEquals(
                    "at the exit the user's task is back on the main screen, and the display's release has begun",
                    TaskRow.MAIN_DISPLAY to listOf(display),
                    atExit.get(),
                )
                shutDown.countDown()
            }
        } finally {
            lifecycleThread.quitSafely()
            lifecycleThread.join(TimeUnit.SECONDS.toMillis(WAIT_S))
        }
        assertEquals("the release went on after the shutdown", listOf(true), waited)
        assertEquals(TaskRow.MAIN_DISPLAY, taskDisplay(USERS))
    }

    /** The lifecycle's host as the helper wires it, on [helper]; [exit] runs where the helper would end its process. */
    private fun lifecycleHost(exit: () -> Unit) =
        object : LifecycleDriver.Host {
            override fun deliver(nonce: String) = HelperLifecycle.Outcome.Accepted(1, nonce)

            override fun appRunning() = true

            override fun appGenuine() = true

            override fun beginShutdown() = helper.capabilities.beginShutdown()

            override fun releaseAll() = helper.core.releaseAll()

            override fun exit(
                code: Int,
                why: String,
            ) = exit()
        }

    /** The display [taskId] is on in the system's list. */
    private fun taskDisplay(taskId: Int): Int =
        atm.tasks.single { it.taskId == taskId }.let { TaskInfo::class.java.getField("displayId").getInt(it) }

    private companion object {
        const val USERS = 40
        const val AGENTS = 50
        const val WAIT_S = 5L
        const val TOTAL_S = 30L
        const val GRACE_MS = 10_000L
        const val CHECK_MS = 30_000L
        val NONCE = "a".repeat(64)
        val CLOCK = ComponentName("com.clock", "com.clock.Main")
        val NEWS = ComponentName("com.news", "com.news.Main")
    }
}
