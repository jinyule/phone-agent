package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.log
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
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
 * activity and by the window the page is in, and reads back only the field of that window
 * ([TypeStepBench]): another app's field that comes up first or instead, another page of the
 * search app, or another window on the display beside the search page, is not typed into nor
 * taken for the read back.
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

    @Test
    fun aFieldOfAnotherWindowBesideTheSearchPageIsNotTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.searchPageBeside()
                }

            assertEquals(lines.toString(), emptyList<String>(), bench.otherField.sent())
            assertTrue(lines.toString(), "; no search field after " in lines[0])
            assertEquals("FAIL: type, read back", lines.last())
        }

    @Test
    fun aFieldOfAnotherWindowBesideTheSearchPageIsNotTheReadBack() =
        runTest {
            val bench = TypeStepBench(this)
            // The typing lands, then the search page loses its field while another window beside
            // it happens to show the same text.
            bench.otherField.text = "wifi"
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) launch { bench.searchPageBeside() }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(lines.toString(), emptyList<String>(), bench.otherField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED "))
        }

    @Test
    fun aFieldThatLeftTheSearchPagesWindowBeforeTheTypingIsNotTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            var up = false
            var seen = false
            // The read that finds the search page's field is the last before the typing's own:
            // that one finds the page showing only its title, beside another app's field.
            bench.host.onWindows = {
                if (seen) {
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(bench.title())
                    bench.host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
                    bench.besideTheTitle()
                    bench.host.onWindows = {}
                }
                seen = up
            }
            val lines =
                bench.typeStep {
                    delay(4_000)
                    bench.searchPage()
                    up = true
                }

            assertEquals(lines.toString(), emptyList<String>(), bench.searchField.sent())
            assertEquals(lines.toString(), emptyList<String>(), bench.otherField.sent())
            assertTrue(lines.toString(), lines[0].contains("; search field after "))
            assertTrue(lines.toString(), lines[1].startsWith("type: FAILED the search field left window 2: "))
            assertEquals("FAIL: type, read back", lines.last())
        }

    @Test
    fun anotherFieldInTheSearchPagesWindowBeforeTheTypingIsNotTypedInto() =
        runTest {
            val bench = TypeStepBench(this)
            val another = bench.anotherSearchField()
            var up = false
            var seen = false
            // The read that finds the search page's field is the last before the typing's own:
            // that one finds the same window showing another field in its place.
            bench.host.onWindows = {
                if (seen) {
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(another)
                    bench.host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
                    bench.host.onWindows = {}
                }
                seen = up
            }
            val lines =
                bench.typeStep {
                    delay(4_000)
                    bench.searchPage()
                    up = true
                }

            assertEquals(lines.toString(), emptyList<String>(), another.sent())
            assertEquals(lines.toString(), emptyList<String>(), bench.searchField.sent())
            assertTrue(lines.toString(), lines[1].startsWith("type: FAILED the search field left window 2: "))
            assertEquals("FAIL: type, read back", lines.last())
        }

    @Test
    fun theSearchFieldReadBackAfterItsWindowChangedAroundIt() =
        runTest {
            val bench = TypeStepBench(this)
            // The typing lands and a button comes up beside the field (on the device the page shows
            // one more element once typed into): a new label in the window is a new context, so the
            // field comes back under a new ref.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.searchField.text = "wifi"
                    val clear = button("Clear", Rect(900, 100, 1000, 200), SEARCH_PKG)
                    val root =
                        node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(bench.searchField, clear)
                    bench.host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: ok field value wifi "))
        }

    @Test
    fun theSearchPageInANewWindowIsNotTheReadBack() =
        runTest {
            val bench = TypeStepBench(this)
            // The typing lands, then the search page comes up again in a window of its own whose
            // field, of the same view id, happens to show the same text: not the window the field
            // was typed in.
            val again =
                bench.field(SEARCH_PKG).apply {
                    viewIdResourceName = bench.searchField.viewIdResourceName
                    text = "wifi"
                }
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    launch { bench.page(again, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 4) }
                }
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: FAILED field value null "))
        }

    @Test
    fun theSearchPageAloneIsTypedIntoAndReadBack() =
        runTest {
            val bench = TypeStepBench(this)
            // Reads copy the fake node, so it shows the text once the original has it; the typing's
            // own check reads its copy, which never does (the type line fails here, see the bench).
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) bench.searchField.text = "wifi"
                true
            }
            val lines = bench.searchPageAfter(100)

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertTrue(lines.toString(), lines[0].contains("; search field after "))
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: ok field value wifi "))
        }
}
