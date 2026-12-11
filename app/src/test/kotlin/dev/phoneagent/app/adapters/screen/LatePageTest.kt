package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.OutcomeNote
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

private const val SETTINGS = "com.android.settings"
private const val SEARCH = "com.google.android.settings.intelligence"

/** The default quiet window and late window of [ScreenTimings], as literals so the defaults are pinned too. */
private const val QUIET_MS = 300L
private const val LATE_MS = 2_000L

/**
 * A page another app starts may be drawn after the display has settled (on the emulator, Settings'
 * search page 1228 ms after the tap, the click's own event then nothing). After a tap or ENTER that
 * changed nothing, the port keeps watching for a window to come up or change, for at most
 * [ScreenTimings.lateWindowMs], before it reports no change; then the display settles again and
 * is read again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(shadows = [FocusShadow::class])
class LatePageTest {
    private val host = FakeHost()
    private val searchBar = button("Search settings", Rect(0, 200, 1000, 300), SETTINGS)

    @After
    fun noFocus() {
        FocusShadow.focused = null
    }

    /** What an action came to and how long it took, in virtual time. */
    private class Timed(
        val outcome: ActionOutcome,
        val ms: Long,
    ) {
        val pkg: String? get() = outcome.after?.pkg

        override fun toString(): String = "${outcome.effect} on $pkg after $ms ms"
    }

    private fun showSettings() {
        host.show(searchBar, button("Network & internet", Rect(0, 400, 1000, 500), SETTINGS), pkg = SETTINGS)
    }

    private suspend fun showSearchPage() {
        val field =
            node("android.widget.EditText", Rect(0, 100, 1000, 200), SEARCH) {
                isEditable = true
                isFocusable = true
            }
        val root = node("android.widget.FrameLayout", GEOMETRY.pixels, SEARCH).with(field)
        host.windows = mapOf(0 to listOf(window(root, id = 2, layer = 2)))
        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, null, 2))
        host.flow.emit(A11yEvent(0, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, SEARCH, "$SEARCH.Search", 2))
    }

    /**
     * What the app does once touched: [first] at once from window 1 (the click's own event), then
     * the search page [startMs] later, or no page when [startMs] is `null`.
     */
    private fun TestScope.opens(
        startMs: Long?,
        first: Int = AccessibilityEvent.TYPE_VIEW_CLICKED,
    ) {
        launch {
            host.flow.emit(A11yEvent(0, first, SETTINGS, null, 1))
            if (startMs != null) {
                delay(startMs)
                showSearchPage()
            }
        }
    }

    private fun TestScope.clickOpens(startMs: Long?) {
        searchBar.log.answer = { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK) opens(startMs)
            true
        }
    }

    private suspend fun TestScope.timed(act: suspend () -> ActionOutcome): Timed {
        val start = currentTime
        val outcome = act()
        return Timed(outcome, currentTime - start)
    }

    private suspend fun TestScope.tapSearch(
        startMs: Long?,
        timings: ScreenTimings = ScreenTimings(),
    ): Timed {
        showSettings()
        clickOpens(startMs)
        val port = mainPort(host, timings = timings)
        val top = port.snapshot()
        val search = Target.Ref(top.elements.single { it.name == "Search settings" }.ref)
        return timed { port.act(UiAction.Tap(search), top.id, judged = top.id) }
    }

    @Test
    fun aPageDrawnAfterTheDisplaySettledIsTheTapsEffect() =
        runTest {
            val tap = tapSearch(startMs = 1_228)

            assertEquals(ActionOutcome.Status.Ok, tap.outcome.status)
            assertEquals(ActionOutcome.Effect.NEW_APP, tap.outcome.effect)
            assertEquals(SEARCH, tap.pkg)
            assertEquals("the page, then the quiet window", 1_228 + QUIET_MS, tap.ms)
            assertEquals("read again in time", emptySet<OutcomeNote>(), tap.outcome.notes)
        }

    @Test
    fun pagesUpToTheLateWindowAfterTheSettleAreWaitedFor() =
        runTest {
            val starts = listOf(QUIET_MS + 1, 600L, QUIET_MS + LATE_MS - 1)
            val taps =
                starts.associateWith { startMs ->
                    tapSearch(startMs).also { advanceUntilIdle() }.toString()
                }

            assertEquals(starts.associateWith { "NEW_APP on $SEARCH after ${it + QUIET_MS} ms" }, taps)
        }

    @Test
    fun aTapWhosePageCameBeforeTheSettleIsNotHeldBack() =
        runTest {
            val tap = tapSearch(startMs = 100)

            assertEquals(ActionOutcome.Effect.NEW_APP, tap.outcome.effect)
            assertEquals(100 + QUIET_MS, tap.ms)
        }

    @Test
    fun aPageLaterThanTheLateWindowIsNotWaitedFor() =
        runTest {
            val tap = tapSearch(startMs = QUIET_MS + LATE_MS + 1)

            assertEquals(ActionOutcome.Effect.NO_CHANGE, tap.outcome.effect)
            assertEquals(SETTINGS, tap.pkg)
            assertEquals(QUIET_MS + LATE_MS, tap.ms)
            assertEquals("no window came in the wait", emptySet<OutcomeNote>(), tap.outcome.notes)
        }

    @Test
    fun aTapThatChangesNothingIsReadOnceAndWaitsTheLateWindowMore() =
        runTest {
            val tap = tapSearch(startMs = null)

            assertEquals(ActionOutcome.Effect.NO_CHANGE, tap.outcome.effect)
            assertEquals("the read right after the settle", SnapshotId("s3"), tap.outcome.after?.id)
            assertEquals(QUIET_MS + LATE_MS, tap.ms)
        }

    @Test
    fun changesInsideTheWindowDoNotEndTheLateWindow() =
        runTest {
            // A clock ticking in the app's window from the end of the settle: content changes, never a window.
            launch {
                delay(QUIET_MS)
                repeat(4) {
                    delay(400)
                    host.flow.emit(contentChanged(SETTINGS).copy(windowId = 1))
                }
            }
            val tap = tapSearch(startMs = null)

            assertEquals(ActionOutcome.Effect.NO_CHANGE, tap.outcome.effect)
            assertEquals(SnapshotId("s3"), tap.outcome.after?.id)
            assertEquals(QUIET_MS + LATE_MS, tap.ms)
        }

    @Test
    fun aLateWindowOfZeroDoesNotWait() =
        runTest {
            val tap = tapSearch(startMs = 1_228, timings = ScreenTimings(lateWindowMs = 0))

            assertEquals(ActionOutcome.Effect.NO_CHANGE, tap.outcome.effect)
            assertEquals(QUIET_MS, tap.ms)
        }

    @Test
    fun aTapAtAPointThatOpensAPageLateWaitsForIt() =
        runTest {
            showSettings()
            host.onGesture = { opens(startMs = 1_228) }
            val port = mainPort(host)
            val top = port.snapshot()

            val tap = timed { port.act(UiAction.Tap(Target.Point(500, 125)), top.id, judged = top.id) }

            assertEquals(ActionOutcome.Effect.NEW_APP, tap.outcome.effect)
            assertEquals(SEARCH, tap.pkg)
            assertEquals(1_228 + QUIET_MS, tap.ms)
        }

    @Test
    fun enterThatOpensAPageLateWaitsForIt() =
        runTest {
            val field =
                node("android.widget.EditText", Rect(0, 200, 1000, 300), SETTINGS) {
                    isEditable = true
                    isFocused = true
                    addAction(AccessibilityAction.ACTION_IME_ENTER)
                }
            FocusShadow.focused = field
            host.show(field, pkg = SETTINGS)
            field.log.answer = { action, _ ->
                if (action == AccessibilityAction.ACTION_IME_ENTER.id) {
                    opens(startMs = 1_228, first = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                }
                true
            }

            val enter = timed { mainPort(host).act(UiAction.Key(SystemKey.ENTER), on = null, judged = null) }

            assertEquals(ActionOutcome.Effect.NEW_APP, enter.outcome.effect)
            assertEquals(SEARCH, enter.pkg)
            assertEquals(1_228 + QUIET_MS, enter.ms)
        }

    @Test
    fun aPressTheAppDidNotAcceptDoesNotWaitTheLateWindow() =
        runTest {
            showSettings()
            searchBar.log.answer = { _, _ -> false }
            val port = mainPort(host)
            val top = port.snapshot()
            val search = Target.Ref(top.elements.single { it.name == "Search settings" }.ref)

            val tap = timed { port.act(UiAction.Tap(search), top.id, judged = top.id) }

            assertTrue(tap.toString(), tap.outcome.status is ActionOutcome.Status.Failed)
            assertEquals("the click's quiet window, then the settle's", 2 * QUIET_MS, tap.ms)
        }

    @Test
    fun otherActionsThatChangeNothingDoNotWaitTheLateWindow() =
        runTest {
            showSettings()

            val back = timed { mainPort(host).act(UiAction.Key(SystemKey.BACK), on = null, judged = null) }

            assertEquals(ActionOutcome.Effect.NO_CHANGE, back.outcome.effect)
            assertEquals("no event: the settle's own cap, nothing more", ScreenTimings().settleCapMs, back.ms)
        }
}
