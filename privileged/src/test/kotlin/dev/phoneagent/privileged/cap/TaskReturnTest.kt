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
import org.robolectric.shadows.ShadowLog

/**
 * Before an agent display is released, the tasks on it that an earlier read of the task list saw
 * on another display go back to the main screen, so the release does not destroy them: a task of
 * the user's that an app on the agent display (a launcher trampoline, say) moved there. Reached
 * through the generated Proxy as the app reaches it.
 */
@RunWith(RobolectricTestRunner::class)
class TaskReturnTest {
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
            TaskInfo::class.java
                .getField(
                    "displayId",
                ).setInt(it, displayId)
        }
    }

    @Test
    fun aTaskSeenOnTheMainScreenGoesBackThereBeforeItsDisplayIsReleased() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        val releasesBeforeTheMove = mutableListOf<Int>()
        atm.onMove = { _, _ -> releasesBeforeTheMove += helper.releaseAttempts.size }

        helper.core.releaseDisplay(display)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
        assertEquals("moved while the display was still there", listOf(0), releasesBeforeTheMove)
        assertEquals(listOf(display), helper.releaseAttempts)
    }

    @Test
    fun aTaskSeenOnAnyOtherDisplayGoesToTheMainScreenToo() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, FOREIGN, CLOCK)
        read()
        systemMoves(USERS, display)

        helper.core.releaseDisplay(display)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun tasksOnlyEverSeenOnTheAgentsDisplaysGoWithTheirDisplay() {
        val display = helper.display()
        val other = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        atm.tasks += CapabilityHarness.task(FROM_OTHER, other, MAIL)
        read()
        systemMoves(FROM_OTHER, display)
        read()

        helper.core.releaseDisplay(display)

        assertEquals("nothing moved", emptyList<Pair<Int, Int>>(), atm.moved)
        assertEquals(listOf(display), helper.releaseAttempts)
    }

    @Test
    fun onlyTheTasksOnTheReleasedDisplayMove() {
        val display = helper.display()
        val other = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tasks += CapabilityHarness.task(STILL_MAIN, TaskRow.MAIN_DISPLAY, MAIL)
        read()
        systemMoves(USERS, other)

        helper.core.releaseDisplay(display)

        assertEquals(
            "the user's task is on the other display, the main one is left alone",
            emptyList<Pair<Int, Int>>(),
            atm.moved,
        )
    }

    @Test
    fun aTaskLeftOutOfACutReadIsNotKnownToBeTheUsersAndGoesWithTheDisplay() {
        val display = helper.display()
        repeat(MAX_TASKS) { atm.tasks += CapabilityHarness.task(FILLER + it, TaskRow.MAIN_DISPLAY, MAIL) }
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        atm.tasks.add(0, atm.tasks.removeAt(atm.tasks.lastIndex))

        helper.core.releaseDisplay(display)

        assertEquals("a known gap: only tasks a read saw elsewhere go back", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun theDisplayIsReleasedWhenTheTaskCannotBeMoved() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tasks += CapabilityHarness.task(SECOND, TaskRow.MAIN_DISPLAY, MAIL)
        read()
        systemMoves(USERS, display)
        systemMoves(SECOND, display)
        atm.onMove = { taskId, _ -> check(taskId != USERS) { "task $taskId is gone" } }
        helper.commands.answer = { CommandResult(1, "Error: no such task") }
        ShadowLog.clear()

        helper.core.releaseDisplay(display)

        assertEquals(
            "the am fallback was tried",
            listOf(listOf("am", "display", "move-stack", "$USERS", "${TaskRow.MAIN_DISPLAY}")),
            helper.commands.of("am"),
        )
        assertEquals("the next task still went back", listOf(SECOND to TaskRow.MAIN_DISPLAY), atm.moved)
        assertEquals(listOf(display), helper.releaseAttempts)
        assertTrue(logged("task $USERS could not be returned to the main screen"))
    }

    @Test
    fun aMoveThatThrowsStopsNeitherTheOtherTasksNorTheRelease() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tasks += CapabilityHarness.task(SECOND, TaskRow.MAIN_DISPLAY, MAIL)
        read()
        systemMoves(USERS, display)
        systemMoves(SECOND, display)
        atm.onMove = { taskId, _ -> check(taskId != USERS) { "task $taskId is gone" } }
        helper.commands.answer = { error("the shell went away") }
        ShadowLog.clear()

        val summary = runCatching { helper.capabilities.releaseAll() }

        assertEquals("releaseAll did not fail", null, summary.exceptionOrNull())
        assertEquals("the next task still went back", listOf(SECOND to TaskRow.MAIN_DISPLAY), atm.moved)
        assertEquals(listOf(display), helper.releaseAttempts)
        assertTrue(summary.getOrThrow(), "tasks returned to the main screen 1, failed 1" in summary.getOrThrow())
        assertTrue(logged("task $USERS could not be returned to the main screen"))
    }

    @Test
    fun theDisplayIsReleasedWhenTheTaskListCannotBeReadAgain() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        atm.tornReads = 1
        ShadowLog.clear()

        val thrown = runCatching { helper.core.releaseDisplay(display) }.exceptionOrNull()

        assertEquals("releaseDisplay did not fail", null, thrown)
        assertEquals(emptyList<Pair<Int, Int>>(), atm.moved)
        assertEquals(listOf(display), helper.releaseAttempts)
        assertTrue(logged("tasks of display $display not returned"))
        assertTrue(logged("the task list is unreadable"))
    }

    @Test
    fun aTaskTheHelperTookBackOntoTheDisplayGoesWithIt() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        read()
        assertTrue("taken back", helper.core.moveTask(AGENTS, display))
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals("the agent's own task is not the user's", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun aTakeBackThatFailsLeavesTheTaskKnownAsSeenElsewhere() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        read()
        atm.onMove = { taskId, _ -> error("task $taskId cannot move now") }
        helper.commands.answer = { CommandResult(1, "Error: no such task") }
        assertFalse("not taken back", helper.core.moveTask(AGENTS, display))
        atm.onMove = { _, _ -> }
        systemMoves(AGENTS, display)
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals(listOf(AGENTS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aTaskTheHelperMovesToTheMainScreenFromElsewhereStaysKnownAsSeenElsewhere() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        systemMoves(AGENTS, FOREIGN)
        assertTrue("moved to the main screen from another display", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        systemMoves(AGENTS, display)
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals(listOf(AGENTS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aTaskMovedBetweenTheAgentsDisplaysStaysKnownAsSeenElsewhere() {
        val display = helper.display()
        val other = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        assertTrue("moved on the same display", helper.core.moveTask(USERS, display))
        assertTrue("moved to the other display", helper.core.moveTask(USERS, other))
        atm.moved.clear()

        helper.core.releaseDisplay(other)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun releaseAllReturnsTheTasksOfEveryDisplayFirstAndSaysHowMany() {
        val display = helper.display()
        val other = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tasks += CapabilityHarness.task(SECOND, TaskRow.MAIN_DISPLAY, MAIL)
        atm.tasks += CapabilityHarness.task(AGENTS, other, NEWS)
        read()
        systemMoves(USERS, display)
        systemMoves(SECOND, other)
        val releasesBeforeTheMoves = mutableListOf<Int>()
        atm.onMove = { taskId, _ ->
            releasesBeforeTheMoves += helper.releaseAttempts.size
            check(taskId != SECOND) { "task $taskId is gone" }
        }
        helper.commands.answer = { CommandResult(1, "Error: no such task") }

        val summary = helper.capabilities.releaseAll()

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
        assertEquals("moved while the displays were still there", listOf(0, 0), releasesBeforeTheMoves)
        assertEquals(setOf(display, other), helper.releaseAttempts.toSet())
        assertTrue(summary, "tasks returned to the main screen 1, failed 1, displays released 2" in summary)
    }

    @Test
    fun releaseAllReturnsTheTasksOfADisplayWaitingForCleanup() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        atm.onMove = { taskId, _ -> error("task $taskId cannot move now") }
        helper.commands.answer = { CommandResult(1, "Error: no such task") }
        helper.releaseFails = true
        helper.core.releaseDisplay(display)
        assertEquals("its release failed, so it waits for cleanup", listOf(display), helper.releaseAttempts)
        atm.onMove = { _, _ -> }
        helper.releaseFails = false

        val summary = helper.capabilities.releaseAll()

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
        assertTrue(summary, "tasks returned to the main screen 1, failed 0, displays released 1" in summary)
    }

    @Test
    fun theAgentsTaskOnADisplayWaitingForCleanupIsNotSeenAsElsewhere() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        helper.releaseFails = true
        helper.core.releaseDisplay(display)
        read()
        helper.releaseFails = false

        helper.core.releaseDisplay(display)

        assertEquals(emptyList<Pair<Int, Int>>(), atm.moved)
        assertEquals(listOf(display, display), helper.releaseAttempts)
    }

    @Test
    fun releaseAllSaysSoWhenTheTaskListCannotBeRead() {
        helper.display()
        atm.tornReads = 1

        val summary = helper.capabilities.releaseAll()

        assertTrue(
            summary,
            "tasks returned to the main screen none, the task list is unreadable, displays released 1" in summary,
        )
    }

    @Test
    fun releaseAllForgetsWhereTasksWereSeen() {
        helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        helper.capabilities.releaseAll()
        atm.tasks.clear()
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, display, CLOCK)

        helper.core.releaseDisplay(display)

        assertEquals(emptyList<Pair<Int, Int>>(), atm.moved)
    }

    /** Gives [taskId] a window container token, as the system reports one; returns its binder. */
    private fun withToken(taskId: Int): Any {
        val (token, binder) = FakeWindowOrganizerController.windowToken()
        atm.tasks.filter { it.taskId == taskId }.forEach { TaskInfo::class.java.getField("token").set(it, token) }
        return binder
    }

    @Test
    fun aReturnedTaskIsPutAtTheBottomOfTheMainScreenAfterTheMove() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        val binder = withToken(USERS)
        read()
        systemMoves(USERS, display)
        val organizer = checkNotNull(atm.organizer)
        val movesBeforeTheTransaction = mutableListOf<List<Pair<Int, Int>>>()
        organizer.onApply = { movesBeforeTheTransaction += atm.moved.toList() }

        helper.core.releaseDisplay(display)

        assertEquals(listOf(listOf("reorder $binder bottom")), organizer.applied)
        assertEquals("after the move", listOf(listOf(USERS to TaskRow.MAIN_DISPLAY)), movesBeforeTheTransaction)
    }

    @Test
    fun aReturnedTaskTheSystemWillNotPutAtTheBottomStillCountsAsReturned() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        withToken(USERS)
        read()
        systemMoves(USERS, display)
        checkNotNull(atm.organizer).onApply = { throw SecurityException("needs MANAGE_ACTIVITY_TASKS") }
        ShadowLog.clear()

        val summary = helper.capabilities.releaseAll()

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
        assertTrue(summary, "tasks returned to the main screen 1, failed 0, displays released 1" in summary)
        assertTrue(logged("task $USERS is back on the main screen, on top"))
    }

    @Test
    fun aReturnedTaskWithoutATokenOrOrganizerIsLeftOnTop() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tasks += CapabilityHarness.task(SECOND, TaskRow.MAIN_DISPLAY, MAIL)
        withToken(SECOND)
        read()
        systemMoves(USERS, display)
        systemMoves(SECOND, display)
        val organizer = checkNotNull(atm.organizer)
        atm.onMove = { taskId, _ -> if (taskId == SECOND) atm.organizer = null }
        ShadowLog.clear()

        helper.core.releaseDisplay(display)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY, SECOND to TaskRow.MAIN_DISPLAY), atm.moved)
        assertEquals(emptyList<List<String>>(), organizer.applied)
        assertTrue(logged("task $USERS is back on the main screen, on top"))
        assertTrue(logged("task $SECOND is back on the main screen, on top"))
        assertEquals(listOf(display), helper.releaseAttempts)
    }

    @Test
    fun aTaskHandedToTheUserStaysOnTop() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        withToken(AGENTS)

        assertTrue(helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))

        assertEquals(emptyList<List<String>>(), checkNotNull(atm.organizer).applied)
    }

    @Test
    fun releasingTheMainScreenLeavesItsTasksAlone() {
        helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tasks += CapabilityHarness.task(SECOND, TaskRow.MAIN_DISPLAY, MAIL)
        withToken(USERS)
        read()
        // The system refuses a move to the display a task is on, so each one would fall back to am.
        atm.onMove = { taskId, displayId ->
            require(displayId != TaskRow.MAIN_DISPLAY) { "task $taskId is on its display already" }
        }
        helper.commands.answer = { CommandResult(1, "Error") }

        assertNothingDoneByTheReleaseOf(TaskRow.MAIN_DISPLAY)
    }

    @Test
    fun releasingAnotherDisplayLeavesItsTasksThere() {
        helper.display()
        atm.tasks += CapabilityHarness.task(USERS, FOREIGN, CLOCK)
        withToken(USERS)
        read()

        assertNothingDoneByTheReleaseOf(FOREIGN)
    }

    /** Releases [displayId], not the helper's, and checks it read, moved, reordered and released nothing. */
    private fun assertNothingDoneByTheReleaseOf(displayId: Int) {
        val reads = atm.reads
        ShadowLog.clear()

        helper.core.releaseDisplay(displayId)

        assertEquals(emptyList<Pair<Int, Int>>(), atm.moved)
        assertEquals("no am fallback", emptyList<List<String>>(), helper.commands.of("am"))
        assertEquals(emptyList<List<String>>(), checkNotNull(atm.organizer).applied)
        assertEquals("the task list was not read", reads, atm.reads)
        assertEquals(emptyList<Int>(), helper.releaseAttempts)
        assertTrue(logged("releaseDisplay($displayId): not ours"))
    }

    @Test
    fun aReleaseAllThatLeavesADisplayForCleanupKeepsWhereItsTasksWereSeen() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        atm.tornReads = 1
        helper.releaseFails = true
        helper.capabilities.releaseAll()
        assertEquals("its release failed, so it waits for cleanup", listOf(display), helper.releaseAttempts)
        helper.releaseFails = false

        val summary = helper.capabilities.releaseAll()

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
        assertTrue(summary, "tasks returned to the main screen 1, failed 0, displays released 1" in summary)
    }

    @Test
    fun aTaskThatCannotBeMovedIsNotPutAtTheBottom() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        withToken(USERS)
        read()
        systemMoves(USERS, display)
        atm.onMove = { taskId, _ -> error("task $taskId cannot move now") }
        helper.commands.answer = { CommandResult(1, "Error: no such task") }

        helper.core.releaseDisplay(display)

        assertEquals("no transaction", emptyList<List<String>>(), checkNotNull(atm.organizer).applied)
        assertEquals(listOf(display), helper.releaseAttempts)
    }

    @Test
    fun aUsersTaskMovedOffADisplayWaitingForCleanupStaysTheUsers() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        read()
        systemMoves(USERS, display)
        assertTrue("moved on the same display", helper.core.moveTask(USERS, display))
        atm.onMove = { taskId, _ -> error("task $taskId cannot move now") }
        helper.commands.answer = { CommandResult(1, "Error: no such task") }
        helper.releaseFails = true
        helper.core.releaseDisplay(display)
        atm.onMove = { _, _ -> }
        helper.releaseFails = false
        val other = helper.display()
        assertTrue("moved off the display waiting for cleanup", helper.core.moveTask(USERS, other))
        atm.moved.clear()

        helper.core.releaseDisplay(other)

        assertEquals(listOf(USERS to TaskRow.MAIN_DISPLAY), atm.moved)
    }

    @Test
    fun aTaskTakenBackFromAnotherDisplayIsTheAgents() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(AGENTS, display, NEWS)
        assertTrue("handed to the user", helper.core.moveTask(AGENTS, TaskRow.MAIN_DISPLAY))
        read()
        systemMoves(AGENTS, FOREIGN)
        assertTrue("taken back from the other display", helper.core.moveTask(AGENTS, display))
        atm.moved.clear()

        helper.core.releaseDisplay(display)

        assertEquals("the agent's own task is not the user's", emptyList<Pair<Int, Int>>(), atm.moved)
    }

    @Test
    fun releaseDisplayReleasesWhenTheTaskListIsUnavailable() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, display, CLOCK)
        helper.bridge.taskInfoClass = Any::class.java
        ShadowLog.clear()

        val thrown = runCatching { helper.core.releaseDisplay(display) }.exceptionOrNull()

        assertEquals("releaseDisplay did not fail", null, thrown)
        assertEquals(listOf(display), helper.releaseAttempts)
        assertTrue(logged("tasks of display $display not returned"))
    }

    @Test
    fun releaseAllReleasesWhenTheTaskListIsUnavailable() {
        val display = helper.display()
        atm.tasks += CapabilityHarness.task(USERS, display, CLOCK)
        helper.bridge.taskInfoClass = Any::class.java

        val summary = runCatching { helper.capabilities.releaseAll() }

        assertEquals("releaseAll did not fail", null, summary.exceptionOrNull())
        assertEquals(listOf(display), helper.releaseAttempts)
        assertTrue(
            summary.getOrThrow(),
            "tasks returned to the main screen none, the task list is unreadable, displays released 1" in
                summary.getOrThrow(),
        )
    }

    @Test
    fun releaseAllWithoutDisplaysDoesNotReadTheTaskList() {
        atm.tasks += CapabilityHarness.task(USERS, TaskRow.MAIN_DISPLAY, CLOCK)
        atm.tornReads = 1
        val reads = atm.reads
        ShadowLog.clear()

        val summary = helper.capabilities.releaseAll()

        assertEquals("the task list was not read", reads, atm.reads)
        assertTrue(summary, "tasks returned to the main screen 0, failed 0, displays released 0" in summary)
        assertFalse(logged("not returned"))
    }

    private fun logged(text: String): Boolean = ShadowLog.getLogsForTag("PhoneAgentHelper").any { text in it.msg }

    private companion object {
        const val USERS = 40
        const val SECOND = 41
        const val STILL_MAIN = 42
        const val AGENTS = 50
        const val FROM_OTHER = 51
        const val FILLER = 1_000
        const val FOREIGN = 9
        val CLOCK = ComponentName("com.clock", "com.clock.Main")
        val MAIL = ComponentName("com.mail", "com.mail.Inbox")
        val NEWS = ComponentName("com.news", "com.news.Main")
    }
}
