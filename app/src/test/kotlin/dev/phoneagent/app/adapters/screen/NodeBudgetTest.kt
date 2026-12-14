package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The node budget of a read is the port's configured [ScreenTimings.nodeBudget], at least one
 * query: one that allows none fails when it is made, and the port reads the display with the one
 * it was given.
 */
@RunWith(AndroidJUnit4::class)
class NodeBudgetTest {
    @Test
    fun aBudgetOfNoQueryFailsWhenItIsMade() {
        val error = assertThrows(IllegalArgumentException::class.java) { NodeBudget(0) }
        assertEquals("A node budget must be at least 1, got 0", error.message)
    }

    @Test
    fun aBudgetOfOneQueryTakesOne() {
        val budget = NodeBudget(1)
        assertEquals(false, budget.spent)
        assertEquals(listOf(true, false), List(2) { budget.take() })
        assertEquals(true, budget.spent)
    }

    /** A text "T[i]" on line [i]. */
    private fun line(i: Int) = node("android.widget.TextView", Rect(0, i * 100, 500, i * 100 + 100)) { text = "T$i" }

    @Test
    fun thePortReadsWithTheNodeBudgetOfItsTimings() =
        runTest(timeout = 60.seconds) {
            val host = FakeHost()
            host.show(line(0), line(1), line(2))
            // The root and three texts: four queries.
            val within = mainPort(host, timings = ScreenTimings(nodeBudget = 4)).snapshot()
            assertEquals(emptySet<Int>(), within.partialWindows)
            assertEquals(listOf("T0", "T1", "T2"), within.elements.mapNotNull { it.name })
            val short = mainPort(host, timings = ScreenTimings(nodeBudget = 3)).snapshot()
            assertEquals(setOf(1), short.partialWindows)
            assertEquals(listOf("T0", "T1"), short.elements.mapNotNull { it.name })
        }
}
