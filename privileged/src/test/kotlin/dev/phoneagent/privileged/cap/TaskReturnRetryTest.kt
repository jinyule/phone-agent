package dev.phoneagent.privileged.cap

import android.app.TaskInfo
import android.content.ComponentName
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A release that failed is retried: the tasks of a display waiting for cleanup still go back first,
 * and once every display is released, where tasks were seen is forgotten. Which tasks the agent
 * started is forgotten by every releaseAll, a display waiting for cleanup or not.
 */
@RunWith(RobolectricTestRunner::class)
class TaskReturnRetryTest {
    @get:Rule
    val folder = TemporaryFolder()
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

    @Test
    fun aSingleReleaseRetriedOnADisplayWaitingForCleanupReturnsItsTasksFirst() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        atm.tornReads = 1
        helper.releaseFails = true
        helper.core.releaseDisplay(display)
        assertEquals("the list could not be read, so nothing went back", emptyList<Pair<Int, Int>>(), atm.moved)
        helper.releaseFails = false
        val releasesBeforeTheMove = mutableListOf<Int>()
        atm.onMove = { _, _ -> releasesBeforeTheMove += helper.releaseAttempts.size }

        helper.core.releaseDisplay(display)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
        assertEquals("moved before the retried release", listOf(1), releasesBeforeTheMove)
        assertEquals(listOf(display, display), helper.releaseAttempts)
    }

    @Test
    fun aReleaseAllRetriedAfterAPartialFailureForgetsWhereTasksWereSeenOnceAllAreReleased() {
        val first = helper.display()
        val second = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        helper.onRelease = { helper.releaseFails = it == second }
        val partial = helper.capabilities.releaseAll()
        assertTrue(partial, "displays released 1" in partial)
        helper.onRelease = {}
        helper.releaseFails = false
        val retry = helper.capabilities.releaseAll()
        assertTrue(retry, "displays released 1" in retry)
        assertEquals(listOf(first, second, second), helper.releaseAttempts)
        val next = helper.display()
        // No read since the retry: nothing is known of the task any more.
        systemMoves(USERS, next)

        helper.core.releaseDisplay(next)

        assertEquals("forgotten once every display was released", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun aReleaseAllThatLeavesADisplayForCleanupStillForgetsWhichTasksTheAgentStarted() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        assertTrue("taken back while the session lasts", helper.core.moveTask(AGENTS, display))
        assertTrue("handed to the user again", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        helper.releaseFails = true
        helper.capabilities.releaseAll()
        assertEquals("its release failed, so it waits for cleanup", listOf(display), helper.releaseAttempts)
        helper.releaseFails = false
        val next = helper.display()
        atm.moved.clear()

        val taken = helper.core.moveTask(AGENTS, next)

        assertFalse("the task on the main screen is the user's now", taken)
        assertEquals(emptyList<Pair<Int, Int>>(), atm.moved)
    }

    private companion object {
        const val USERS = 40
        const val AGENTS = 50
        val CLOCK = ComponentName("com.clock", "com.clock.Main")
        val NEWS = ComponentName("com.news", "com.news.Main")
    }
}
