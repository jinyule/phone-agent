package dev.phoneagent.app.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.ScreenTimings
import dev.phoneagent.app.adapters.screen.Screenshot
import dev.phoneagent.app.adapters.screen.mainPort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Window captures before the search: the mark, the step's first look and the tap's read back. */
private const val CAPTURES_BEFORE = 3

/** The tap's event, then the quiet window: when the search starts. */
private const val TAP_SETTLED_MS = 300L

/** The longest search for the page, its first read included, as a literal so it is pinned too. */
private const val SEARCH_MS = 5_000L

/**
 * The type step waits for Settings' search page, which another app brings up and which may come
 * after the tap has settled ([TypeStepBench]), for at most [SEARCH_MS] from the start of the search.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class TypeStepTest {
    @Test
    fun aSearchPageThatComesUpQuicklyIsTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertTrue(lines.toString(), lines.first().startsWith("tap search: status=Ok "))
            assertTrue(lines.toString(), lines.first().contains("; search field after "))
        }

    @Test
    fun aSearchPageThatComesUpAfterTheTapSettledIsWaitedFor() =
        runTest {
            val bench = TypeStepBench(this)
            // As on the emulator: the page was drawn 1228 ms after the tap.
            val lines = bench.searchPageAfter(1_228)

            assertEquals(lines.toString(), listOf("wifi"), bench.searchField.sent())
            assertTrue(lines.toString(), lines.first().contains("; search field after "))
            assertTrue(lines.toString(), lines[1].startsWith("type: ") && "pkg=$SEARCH_PKG " in lines[1])
        }

    @Test
    fun aSearchPageAFewSecondsLateIsStillWaitedFor() =
        runTest {
            val bench = TypeStepBench(this)
            val lines = bench.searchPageAfter(4_000)

            assertEquals(lines.toString(), listOf("wifi"), bench.searchField.sent())
        }

    @Test
    fun withoutASearchPageTheStepFailsAndNotesTheTap() =
        runTest {
            val bench = TypeStepBench(this)
            val lines = bench.typeStep {}

            assertTrue(bench.searchField.sent().isEmpty())
            assertTrue(
                lines.toString(),
                lines[0].startsWith("tap search: status=Ok effect=NO_CHANGE after=screen ") &&
                    Regex("; no search field after \\d+ ms: screen s\\d+ pkg=$SETTINGS ") in lines[0],
            )
            assertTrue(lines.toString(), lines[1].startsWith("type: FAILED screen ") && "pkg=$SETTINGS " in lines[1])
            assertEquals("FAIL: type, read back", lines.last())
        }

    /** How long the search for the page took, and the step's lines. */
    private class Search(
        val ms: Long,
        val lines: List<String>,
    )

    /**
     * The type step on a secure screen with no search page coming: captures of the window are at
     * once but the search's first one, which takes [firstReadMs].
     */
    private suspend fun TestScope.searchWithFirstRead(firstReadMs: Long): Search {
        val bench = TypeStepBench(this)
        var captures = 0
        var searchFrom = -1L
        bench.host.takeWindowShot = {
            captures++
            if (captures == CAPTURES_BEFORE + 1) {
                searchFrom = currentTime
                delay(firstReadMs)
            }
            Screenshot.Secure
        }
        bench.clickBrings {}
        val port = mainPort(bench.host, bench.system, timings = ScreenTimings(lateWindowMs = 0))
        assertNull(port.frame())
        val steps = SelfCheckSteps()

        SurfaceScreenChecks.type(port, steps, "wifi", host = { bench.host })

        assertEquals("the search starts as the tap returns", TAP_SETTLED_MS, searchFrom)
        return Search(currentTime - searchFrom, steps.lines())
    }

    @Test
    fun theFiveSecondsForTheSearchPageCountTheFirstRead() =
        runTest {
            val search = searchWithFirstRead(1_000)

            assertEquals(SEARCH_MS, search.ms)
            assertTrue(search.lines.toString(), "; no search field after " in search.lines[0])
        }

    @Test
    fun aFirstReadLongerThanTheFiveSecondsEndsTheSearchWithoutAPage() =
        runTest {
            val search = searchWithFirstRead(6_000)

            assertEquals(SEARCH_MS, search.ms)
            assertTrue(search.lines.toString(), search.lines[0].endsWith(" ms: no read finished"))
            assertEquals("type: FAILED no read finished", search.lines[1])
        }
}
