package dev.phoneagent.app.debug

import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.log
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val SUGGESTIONS_ACTIVITY = "$SEARCH_PKG.SuggestionsActivity"

/**
 * The type step types only into the field of Settings' search page, told by its package and
 * activity, and reads back only that page ([TypeStepBench]): another app's field that comes up
 * first or instead, or another page of the search app, is not typed into.
 */
@RunWith(AndroidJUnit4::class)
class TypeTargetTest {
    @Test
    fun anotherAppsFieldBeforeTheSearchPageIsNotTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            val lines =
                bench.typeStep {
                    delay(2_600)
                    bench.otherPage()
                    delay(2_200)
                    bench.searchPage()
                }

            assertEquals(lines.toString(), emptyList<String>(), bench.otherField.sent())
            assertEquals(lines.toString(), listOf("wifi"), bench.searchField.sent())
        }

    @Test
    fun anotherAppInsteadOfTheSearchPageIsNotTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            val lines =
                bench.typeStep {
                    delay(1_000)
                    bench.otherPage()
                }

            assertEquals(lines.toString(), emptyList<String>(), bench.otherField.sent())
            assertTrue(lines.toString(), "pkg=$OTHER_PKG " in lines[0].substringAfter("; no search field after "))
            assertEquals("FAIL: type, read back", lines.last())
        }

    @Test
    fun anotherPageOfTheSearchAppIsNotTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            val stray = bench.field(SEARCH_PKG)
            val lines =
                bench.typeStep {
                    delay(1_000)
                    bench.page(stray, SEARCH_PKG, SUGGESTIONS_ACTIVITY, windowId = 3)
                }

            assertEquals(lines.toString(), emptyList<String>(), stray.sent())
            val seen = lines[0].substringAfter("; no search field after ")
            assertTrue(lines.toString(), "activity=$SUGGESTIONS_ACTIVITY " in seen)
        }

    @Test
    fun aFieldOfAnotherAppThatShowsTheTextIsNotTheReadBack() =
        runTest {
            val bench = TypeStepBench(this)
            // The typing lands, then another app comes up whose field happens to show the same text.
            bench.otherField.text = "wifi"
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) launch { bench.otherPage() }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED ") && "pkg=$OTHER_PKG " in readBack)
        }
}
