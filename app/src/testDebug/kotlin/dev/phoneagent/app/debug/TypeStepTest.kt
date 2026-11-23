package dev.phoneagent.app.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The type step waits for Settings' search page, which another app brings up and which may come
 * after the tap has settled ([TypeStepBench]).
 */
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
}
