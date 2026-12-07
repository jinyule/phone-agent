package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.log
import dev.phoneagent.app.adapters.screen.mainPort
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

/** How the read back says it cannot confirm a field without a view id. */
private const val NO_VIEW_ID = "; the field has no view id to confirm the read back"

/** When the search page comes up after the click on the search bar. */
private const val PAGE_AFTER_MS = 100L

/** Which read after the page was found shows the twin in the field's place: the port's own, before typing. */
private const val TWIN_READ = 3

/** Reads after the page was found, up to the read back's: the twin's and the read back's among them. */
private const val READS_TO_READ_BACK = 4

/** Where the hidden twin waits, below the search field. */
private val BELOW = Rect(0, 250, 1000, 350)

/**
 * The type step's search field has no view id, and the window has a hidden twin: a field of the
 * same identity, also without a view id, that already shows the text. Once the twin takes the
 * field's place it takes its ref too, and nothing tells the two apart: the read back is not
 * confirmed, whether the field was typed into or already showed the text.
 */
@RunWith(AndroidJUnit4::class)
class TypeNoViewIdTest {
    @Test
    fun aHiddenTwinThatTakesTheTypedFieldsPlaceIsNoReadBack() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            bench.searchField.viewIdResourceName = null
            val twin = hiddenTwin(bench)
            // The typing lands, then the twin shows where the field was and the field goes.
            bench.searchField.log.answer = { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    bench.searchField.text = "wifi"
                    launch {
                        twin.isVisibleToUser = true
                        twin.setBoundsInScreen(Rect().also(bench.searchField::getBoundsInScreen))
                        bench.page(twin, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2)
                    }
                }
                true
            }
            val lines =
                bench.typeStep {
                    delay(PAGE_AFTER_MS)
                    bench.searchPage()
                    bench.showBoth(twin)
                }

            assertEquals(listOf("wifi"), bench.searchField.sent())
            assertEquals(emptyList<String>(), twin.sent())
            val back = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), back.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), back.endsWith(NO_VIEW_ID))
        }

    @Test
    fun aFieldThatShowedTheTextAlreadyIsNotConfirmedByAHiddenTwinThatTakesItsPlace() =
        runTest(timeout = 10.seconds) {
            val bench = TypeStepBench(this)
            bench.searchField.viewIdResourceName = null
            bench.searchField.text = "wifi"
            val twin = hiddenTwin(bench)
            bench.clickBrings {
                delay(PAGE_AFTER_MS)
                bench.searchPage()
                bench.showBoth(twin)
            }
            // The page is found; the third read after that (the port's own, just before it would
            // type) shows the twin in the field's place, and the field gone.
            var found = false
            var reads = 0
            bench.host.onWindows = {
                if (found && ++reads == TWIN_READ) {
                    twin.isVisibleToUser = true
                    twin.setBoundsInScreen(Rect().also(bench.searchField::getBoundsInScreen))
                    val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(twin)
                    bench.host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
                }
            }
            val steps = SelfCheckSteps()
            val port = mainPort(bench.host, bench.system)
            try {
                SurfaceScreenChecks.type(port, steps, "wifi") {
                    found = true
                    bench.host
                }
            } finally {
                port.close()
            }

            val lines = steps.lines()
            assertTrue("the port and the read back read the twin: $lines", reads >= READS_TO_READ_BACK)
            assertEquals(emptyList<String>(), bench.searchField.sent())
            assertEquals(emptyList<String>(), twin.sent())
            assertTrue(lines.toString(), lines.any { it.startsWith("type: ok status=Ok ") })
            val back = lines.single { it.startsWith("read back: ") }
            assertTrue(lines.toString(), back.startsWith("read back: FAILED "))
            assertTrue(lines.toString(), back.endsWith(NO_VIEW_ID))
        }

    /** The search page's window showing the search field and [twin] (hidden while it is not visible). */
    private fun TypeStepBench.showBoth(twin: AccessibilityNodeInfo) {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH_PKG).with(searchField, twin)
        host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
    }

    /** A field of the search page like [TypeStepBench.searchField], hidden below it, showing the text. */
    private fun hiddenTwin(bench: TypeStepBench): AccessibilityNodeInfo =
        bench.field(SEARCH_PKG).apply {
            viewIdResourceName = null
            isVisibleToUser = false
            setBoundsInScreen(BELOW)
            text = "wifi"
        }
}
