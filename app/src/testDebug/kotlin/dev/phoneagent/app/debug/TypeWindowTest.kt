package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.GEOMETRY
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
import kotlin.time.Duration.Companion.seconds

private const val SUGGESTIONS_ACTIVITY = "$SEARCH_PKG.SuggestionsActivity"

/**
 * The type step takes a window for Settings' search page only when the newest activity that window
 * itself said it is, is the search activity ([TypeStepBench]): the activity a read gives the
 * package comes from the package's latest window-state event, which another window of the same
 * app may have sent, so it is not looked at.
 */
@RunWith(AndroidJUnit4::class)
class TypeWindowTest {
    @Test
    fun aWindowOfTheSearchAppWithoutTheSearchPagesOwnEventIsNotTypedInto() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val stray = bench.anotherSearchField()
            // The search page comes up in window 2 and says so; then a window of the same app
            // (window 3) comes up above it, with a field of its own, and says nothing.
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.searchPage()
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(stray)
                    bench.host.windows =
                        mapOf(0 to listOf(window(root, id = 3, layer = 3)) + bench.host.windows.getValue(0))
                }

            assertEquals(lines.toString(), emptyList<String>(), stray.sent())
            assertEquals(lines.toString(), emptyList<String>(), bench.searchField.sent())
            assertEquals("FAIL: type, read back", lines.last())
        }

    @Test
    fun theSearchPageAboveAnotherWindowOfItsAppIsTypedIntoByItsOwnEvent() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val stray = bench.anotherSearchField()
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) bench.searchField.text = "wifi"
                true
            }
            // Another page of the search app (window 2) is under the search page (window 3), and
            // each said which activity it is; the newest event is the search page's.
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.page(stray, SEARCH_PKG, SUGGESTIONS_ACTIVITY, windowId = 2)
                    delay(100)
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(bench.searchField)
                    bench.host.windows =
                        mapOf(0 to listOf(window(root, id = 3, layer = 3)) + bench.host.windows.getValue(0))
                    val state =
                        A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, SEARCH_PKG, SEARCH_ACTIVITY, 3)
                    bench.host.windowStates = listOf(state) + bench.host.windowStates
                    bench.host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 3))
                    bench.host.flow.emit(state)
                }

            assertEquals(lines.toString(), emptyList<String>(), stray.sent())
            assertEquals(lines.toString(), listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: ok field value wifi "))
        }

    /** Window [windowId] of the search app says it is [className] (newest first, as the host keeps them). */
    private suspend fun TypeStepBench.says(
        className: String,
        windowId: Int,
    ) {
        val state = A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, SEARCH_PKG, className, windowId)
        host.windowStates = listOf(state) + host.windowStates
        host.flow.emit(state)
    }

    @Test
    fun aNewerActivityOfAWindowUnderTheSearchPageDoesNotTakeThePageFromIt() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            val stray = bench.anotherSearchField()
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) bench.searchField.text = "wifi"
                true
            }
            // The search page (window 2) said so; then a window of the same app under it (window 3)
            // says it is another activity: the newest event of the app is not the page's.
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.searchPage()
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(stray)
                    bench.host.windows = mapOf(0 to bench.host.windows.getValue(0) + window(root, id = 3, layer = 1))
                    bench.says(SUGGESTIONS_ACTIVITY, windowId = 3)
                }

            assertEquals(lines.toString(), emptyList<String>(), stray.sent())
            assertEquals(lines.toString(), listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: ok field value wifi "))
        }

    @Test
    fun aWindowWhoseNewestActivityIsAnotherIsNotTheSearchPage() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            // The search page's window said it is the search activity, then that it is another one.
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.searchPage()
                    bench.says(SUGGESTIONS_ACTIVITY, windowId = 2)
                }

            assertEquals(lines.toString(), emptyList<String>(), bench.searchField.sent())
            assertEquals("FAIL: type, read back", lines.last())
        }

    @Test
    fun anEventOfTheSearchPagesWindowThatNamesNoActivityLeavesItThePage() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) bench.searchField.text = "wifi"
                true
            }
            // A pane of the page changed: its window sends a state change naming a view, not an activity.
            val lines =
                bench.typeStep {
                    delay(100)
                    bench.searchPage()
                    bench.says("android.widget.FrameLayout", windowId = 2)
                }

            assertEquals(lines.toString(), listOf("wifi"), bench.searchField.sent())
            val readBack = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), readBack.startsWith("read back: ok field value wifi "))
        }
}
