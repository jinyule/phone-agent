package dev.phoneagent.app.debug

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.phoneagent.app.adapters.screen.A11yEvent
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.GEOMETRY
import dev.phoneagent.app.adapters.screen.ScreenSystem
import dev.phoneagent.app.adapters.screen.TestSystem
import dev.phoneagent.app.adapters.screen.button
import dev.phoneagent.app.adapters.screen.log
import dev.phoneagent.app.adapters.screen.mainPort
import dev.phoneagent.app.adapters.screen.node
import dev.phoneagent.app.adapters.screen.show
import dev.phoneagent.app.adapters.screen.window
import dev.phoneagent.app.adapters.screen.with
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

internal const val SEARCH_PKG = "com.google.android.settings.intelligence"
internal const val SEARCH_ACTIVITY = "$SEARCH_PKG.modules.search.activity.SearchActivity"
internal const val OTHER_PKG = "com.example.notes"
internal const val OTHER_ACTIVITY = "$OTHER_PKG.EditActivity"

/**
 * Settings with a search bar on a fake host, for the type step: clicking the bar sends
 * VIEW_CLICKED at once and then runs what the cell scripts (which pages come up, and when).
 * Settings' search page and another app's page each show one text field. The fake fields never
 * show what was typed (Robolectric hands out copies), so cells check what was sent to a field
 * ([sent]), not that it reads back.
 */
internal class TypeStepBench(
    private val scope: TestScope,
) {
    val host = FakeHost()

    /** The search page's field, with the view id Settings' search field has. */
    val searchField = field(SEARCH_PKG).apply { viewIdResourceName = "$SEARCH_PKG:id/search_src_text" }
    val otherField = field(OTHER_PKG)

    /** Tells the pages of these cells apart from their other windows, as the device does. */
    val system: ScreenSystem =
        object : ScreenSystem by TestSystem() {
            override fun isActivity(
                packageName: String,
                className: String,
            ): Boolean = className.endsWith("Activity")
        }

    /** A focusable text field of [pkg]. */
    fun field(pkg: String): AccessibilityNodeInfo {
        val bounds = Rect(0, 100, 1000, 200)
        return node("android.widget.EditText", bounds, pkg) {
            isEditable = true
            isFocusable = true
        }
    }

    /** Shows Settings; a click on its search bar sends its event, then runs [after]. */
    fun clickBrings(after: suspend () -> Unit) {
        val bar = button("Search settings", Rect(0, 200, 1000, 300), SETTINGS)
        val row = button("Network & internet", Rect(0, 400, 1000, 500), SETTINGS)
        host.show(bar, row, pkg = SETTINGS)
        bar.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                scope.launch {
                    host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_VIEW_CLICKED, SETTINGS, null, 1))
                    after()
                }
            }
            true
        }
    }

    /** Shows [field] alone in window [windowId] of [pkg], as its activity [activity]. */
    suspend fun page(
        field: AccessibilityNodeInfo,
        pkg: String,
        activity: String,
        windowId: Int,
    ) {
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, pkg).with(field)
        host.windows = mapOf(0 to listOf(window(root, id = windowId, layer = 2)))
        val state = A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, pkg, activity, windowId)
        host.windowStates = listOf(state)
        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, windowId))
        host.flow.emit(state)
    }

    suspend fun searchPage() = page(searchField, SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2)

    /**
     * Settings' search page in window 2 showing only a title, not its field, above a window of
     * another app (window 3) that shows [otherField]: both on the display at once.
     */
    suspend fun searchPageBeside() {
        page(title(), SEARCH_PKG, SEARCH_ACTIVITY, windowId = 2)
        besideTheTitle()
    }

    /** Puts a window of another app (window 3) showing [otherField] under the windows shown now. */
    fun besideTheTitle() {
        val other = node("android.widget.FrameLayout", GEOMETRY.pixels, OTHER_PKG).with(otherField)
        host.windows = mapOf(0 to host.windows.getValue(0) + window(other, id = 3, layer = 1))
    }

    /** Settings' search page without its field: only its title. */
    fun title(): AccessibilityNodeInfo {
        val bounds = Rect(0, 0, 400, 80)
        return node("android.widget.TextView", bounds, SEARCH_PKG) { text = "Search settings" }
    }

    suspend fun otherPage() = page(otherField, OTHER_PKG, OTHER_ACTIVITY, windowId = 3)

    /**
     * Another text field of the search app where [searchField] is, with a view id of its own: not
     * the same element ([dev.phoneagent.app.adapters.screen.ElementIdentity]), so it gets a ref of its own.
     */
    fun anotherSearchField(): AccessibilityNodeInfo =
        field(SEARCH_PKG).apply { viewIdResourceName = "$SEARCH_PKG:id/another_field" }

    /** Runs the type step of "wifi" on Settings, the click then running [after]; its lines. */
    suspend fun typeStep(after: suspend () -> Unit): List<String> {
        clickBrings(after)
        val steps = SelfCheckSteps()
        SurfaceScreenChecks.type(scope.mainPort(host, system), steps, "wifi", host = { host })
        return steps.lines()
    }

    /** [typeStep] with the search page coming up [startMs] after the click. */
    suspend fun searchPageAfter(startMs: Long): List<String> =
        typeStep {
            delay(startMs)
            searchPage()
        }
}

/** The texts sent to this field with SET_TEXT, in order. */
internal fun AccessibilityNodeInfo.sent(): List<String> =
    log.actions
        .filter { it.first == AccessibilityNodeInfo.ACTION_SET_TEXT }
        .map {
            it.second
                ?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                .toString()
        }
