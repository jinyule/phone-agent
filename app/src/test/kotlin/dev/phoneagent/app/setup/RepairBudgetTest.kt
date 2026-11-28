package dev.phoneagent.app.setup

import org.junit.Assert.assertEquals
import org.junit.Test

/** [RepairBudget]: how many repairs may start within the window, on its clock. */
class RepairBudgetTest {
    private val log = MemoryRepairLog()
    private var now = 0L
    private val budget = RepairBudget(log, { now }, limit = 2, windowMs = WINDOW_MS)

    /** Takes from the budget at [at]. */
    private fun takeAt(at: Long): Boolean {
        now = at
        return budget.take()
    }

    @Test
    fun `at most the limit start within the window, and one leaves it a whole window after it started`() {
        assertRows(
            listOf(
                Triple("first", takeAt(1_000), true),
                Triple("second", takeAt(1_010), true),
                Triple("third, soon after", takeAt(1_020), false),
                Triple("a moment before the first leaves", takeAt(1_000 + WINDOW_MS - 1), false),
                Triple("as the first leaves", takeAt(1_000 + WINDOW_MS), true),
                Triple("kept", log.times, listOf(1_010L, 1_000L + WINDOW_MS)),
            ),
        )
    }

    @Test
    fun `starts at the same moment count too`() {
        log.times = listOf(700, 700)
        assertEquals(false, takeAt(700))
    }

    @Test
    fun `a refused start keeps nothing`() {
        log.times = listOf(500, 600)
        assertEquals(false, takeAt(700))
        assertEquals(listOf(500L, 600L), log.times)
    }

    @Test
    fun `a time ahead of the clock does not count, and is not kept`() {
        // From before the phone restarted: the time since boot began anew.
        log.times = listOf(5_000, 6_000)
        assertEquals(true, takeAt(100))
        assertEquals(listOf(100L), log.times)
    }

    @Test
    fun `times from before a restart that the clock has reached count, until a whole window after them`() {
        // Kept before the phone restarted, yet no later than the time since boot now: they read as this boot's.
        log.times = listOf(100, 150)
        assertRows(
            listOf(
                Triple("at the later one", takeAt(150), false),
                Triple("a moment before the first leaves", takeAt(100 + WINDOW_MS - 1), false),
                Triple("as the first leaves", takeAt(100 + WINDOW_MS), true),
                Triple("kept", log.times, listOf(150L, 100L + WINDOW_MS)),
            ),
        )
    }

    private companion object {
        const val WINDOW_MS = 600_000L
    }
}
