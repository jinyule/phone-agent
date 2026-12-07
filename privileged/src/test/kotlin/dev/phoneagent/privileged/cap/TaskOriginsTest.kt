package dev.phoneagent.privileged.cap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which reads of the task list [TaskOrigins] records from, around a forget and a clear. */
class TaskOriginsTest {
    private val origins = TaskOrigins { emptySet() }

    private fun onTheMainScreen(taskId: Int) = listOf(TaskRow(taskId, TaskRow.MAIN_DISPLAY, listOf("com.clock")))

    @Test
    fun aReadBegunBeforeAClearRecordsNothingAfterIt() {
        val before = origins.beginRead()
        origins.clear()

        before(onTheMainScreen(USERS))

        assertFalse(origins.cameFromElsewhere(USERS))
    }

    @Test
    fun aReadBegunBeforeAForgetAndAClearDoesNotRecordTheTaskAgain() {
        val before = origins.beginRead()
        origins.forget(USERS)
        origins.clear()

        before(onTheMainScreen(USERS))

        assertFalse(origins.cameFromElsewhere(USERS))
    }

    @Test
    fun aReadBegunAfterAClearIsRecorded() {
        val before = origins.beginRead()
        origins.clear()
        val after = origins.beginRead()

        before(onTheMainScreen(OTHER))
        after(onTheMainScreen(USERS))

        assertTrue(origins.cameFromElsewhere(USERS))
        assertFalse(origins.cameFromElsewhere(OTHER))
    }

    @Test
    fun aReadBegunAfterAForgetAndAClearRecordsTheTaskAgain() {
        origins.forget(USERS)
        origins.clear()
        val after = origins.beginRead()

        after(onTheMainScreen(USERS))

        assertTrue(origins.cameFromElsewhere(USERS))
    }

    private companion object {
        const val USERS = 40
        const val OTHER = 41
    }
}
