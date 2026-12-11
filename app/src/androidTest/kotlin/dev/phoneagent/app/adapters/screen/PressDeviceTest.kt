package dev.phoneagent.app.adapters.screen

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.graphics.Region
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.phoneagent.app.debug.selfCheckAnalyzer
import dev.phoneagent.app.service.AgentAccessibility
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * Presses by ref on [PressActivity] on the main display (fix list fwd S1): which element a press
 * goes to through a wrapper, at both details, short and long; that a press the screen gives to
 * another element since the plan is stale (MOVED) and touches nothing; and that a press the
 * element refuses is not made up for with a touch. Also touches at a point, a press by ref that no
 * element takes (a touch at the center of the text) and a tap at the text's center: made when
 * nothing came over the point since the plan, stale (MOVED) and not made when a popup window did,
 * whether it holds a button or a view that takes no click; and a tap at a point on the soft
 * keyboard, never made. Every count of the page is read back once the page is at rest, so a click
 * or touch made late would show; the gestures asked of the accessibility service are counted too,
 * at the boundary they are dispatched through, so a touch that changes nothing on the page (a key
 * that types nothing, a lone DOWN) shows there.
 *
 * Run as [AndroidScreenDeviceTest] says, with `-e class dev.phoneagent.app.adapters.screen.PressDeviceTest`;
 * it connects and restores the accessibility service the same way. Results are logged under tag
 * `WP07`. Each table runs every cell and then fails with all the cells that went wrong.
 */
@RunWith(AndroidJUnit4::class)
class PressDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName

    /** Gestures the port asked of the accessibility service: what reached the dispatch boundary. */
    private val gestureRequests = AtomicInteger()
    private val screen =
        AndroidScreen(
            surface = SurfaceRef(Display.DEFAULT_DISPLAY, SurfaceKind.MAIN),
            connection = { AgentAccessibility.host.value?.let { CountedGestures(it, gestureRequests) } },
            system = AndroidScreenSystem(context),
            analyzer = selfCheckAnalyzer(context),
        )

    /** The counts of the page: parent clicks, parent long clicks, child clicks, child long clicks. */
    private data class Counts(
        val parentClicks: Int,
        val parentLongClicks: Int,
        val childClicks: Int,
        val childLongClicks: Int,
    ) {
        companion object {
            val NONE = Counts(0, 0, 0, 0)

            /** One click (long click when [long]) of the parent, or of the child when [child]. */
            fun one(
                child: Boolean,
                long: Boolean,
            ) = Counts(
                parentClicks = if (!child && !long) 1 else 0,
                parentLongClicks = if (!child && long) 1 else 0,
                childClicks = if (child && !long) 1 else 0,
                childLongClicks = if (child && long) 1 else 0,
            )
        }
    }

    private class Cell(
        val detail: SnapshotDetail,
        val long: Boolean,
    ) {
        override fun toString(): String = "$detail long=$long"
    }

    private val cells = SnapshotDetail.entries.flatMap { detail -> listOf(false, true).map { Cell(detail, it) } }

    private fun ScreenSnapshot.count(viewId: String): Int =
        checkNotNull(elements.singleOrNull { it.resourceId == viewId }?.name?.toIntOrNull()) {
            "no count $viewId on screen $id: ${elements.map { "${it.resourceId}=${it.name}" }}"
        }

    private fun ScreenSnapshot.counts() =
        Counts(count("parent_clicks"), count("parent_long_clicks"), count("child_clicks"), count("child_long_clicks"))

    private fun ScreenSnapshot.label() = elements.single { it.resourceId == "press_label" }

    /**
     * Touches of the text, clicks of the popup's button and touches going down on it, and touches of
     * the plain popup.
     */
    private data class Touches(
        val label: Int,
        val popupClicks: Int,
        val popupDowns: Int,
        val popupTouches: Int,
    )

    private fun ScreenSnapshot.touches() =
        Touches(count("label_touches"), count("popup_clicks"), count("popup_downs"), count("popup_touches"))

    private var runs = 0

    /**
     * Opens the page anew (all counts 0) with [extras], and a snapshot at [detail] once it is in
     * front, the page it replaced is gone (a snapshot of both would plan on the old one) and it is
     * at rest (a late event of its window would count as the proof of a press answered `false`).
     */
    private suspend fun open(
        detail: SnapshotDetail,
        vararg extras: Pair<String, Boolean>,
    ): ScreenSnapshot {
        val run = "run ${++runs}"
        val intent =
            Intent()
                .setClassName(testPackage, PressActivity::class.java.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(PressActivity.RUN, run)
        extras.forEach { (key, value) -> intent.putExtra(key, value) }
        context.startActivity(intent)
        val shown = { snapshot: ScreenSnapshot ->
            snapshot.pkg == testPackage &&
                snapshot.elements.count { it.resourceId == "press_label" } == 1 &&
                snapshot.elements.any { it.resourceId == "press_run" && it.name == run }
        }
        until(detail, shown)
        rest()
        return until(detail, shown)
    }

    /** The first snapshot at [detail] for which [done] holds, reading again on each change. */
    private suspend fun until(
        detail: SnapshotDetail,
        done: (ScreenSnapshot) -> Boolean,
    ): ScreenSnapshot =
        withTimeout(CHANGE_TIMEOUT_MS) {
            var shown = screen.snapshot(SnapshotOptions(detail = detail))
            while (!done(shown)) {
                screen.awaitChange(CHANGE_TIMEOUT_MS)
                shown = screen.snapshot(SnapshotOptions(detail = detail))
            }
            shown
        }

    /**
     * Waits for the child to show enabled in the accessibility tree, reading the tree itself: a
     * snapshot taken meanwhile could push the planned one out of the port's history.
     */
    private suspend fun childEnables() =
        withTimeout(CHANGE_TIMEOUT_MS) {
            val id = "$testPackage:id/press_child"
            val enabled = {
                checkNotNull(AgentAccessibility.host.value).windowsOn(Display.DEFAULT_DISPLAY).any { window ->
                    window.root?.findAccessibilityNodeInfosByViewId(id)?.any { it.isEnabled } == true
                }
            }
            while (!enabled()) screen.awaitChange(CHANGE_TIMEOUT_MS)
        }

    /** Waits for the popup to show in the accessibility tree, reading the tree itself, as [childEnables]. */
    private suspend fun popupShows() =
        withTimeout(CHANGE_TIMEOUT_MS) {
            val id = "$testPackage:id/popup_content"
            val shown = {
                checkNotNull(AgentAccessibility.host.value).windowsOn(Display.DEFAULT_DISPLAY).any { window ->
                    window.root?.findAccessibilityNodeInfosByViewId(id)?.isNotEmpty() == true
                }
            }
            while (!shown()) screen.awaitChange(CHANGE_TIMEOUT_MS)
        }

    /**
     * Where the soft keyboard lies on the main display, from the windows the service is given;
     * `null` when there is none.
     */
    private fun keyboard(): Rect? = keyboardRegion()?.bounds

    /** The part of the main display the soft keyboard takes touches on, or `null` when there is none. */
    private fun keyboardRegion(): Region? =
        checkNotNull(AgentAccessibility.host.value)
            .windowsOn(Display.DEFAULT_DISPLAY)
            .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?.let { window -> Region().also(window::getRegionInScreen) }

    /** Whether the soft keyboard comes ([shown]) or goes (not [shown]) within [CHANGE_TIMEOUT_MS]. */
    private suspend fun keyboardTurns(shown: Boolean): Boolean =
        withTimeoutOrNull(CHANGE_TIMEOUT_MS) {
            while ((keyboard() != null) != shown) screen.awaitChange(CHANGE_TIMEOUT_MS)
            true
        } ?: false

    /** Asks the page to show or hide the soft keyboard for its field ([PressActivity.KEYBOARD]). */
    private fun askKeyboard(asked: Int) {
        context.startActivity(
            Intent()
                .setClassName(testPackage, PressActivity::class.java.name)
                .putExtra(PressActivity.KEYBOARD, asked)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    /** Returns once the page shows no change for [REST_MS]. */
    private suspend fun rest() =
        withTimeout(CHANGE_TIMEOUT_MS) {
            while (screen.awaitChange(REST_MS)) {
                log("  waiting for the page to rest")
            }
        }

    /** The counts once the page is at rest. */
    private suspend fun countsAtRest(): Counts {
        rest()
        return screen.snapshot(SnapshotOptions(detail = SnapshotDetail.FULL)).counts()
    }

    /** How a press went: its outcome, the counts at rest and the gestures asked of the service. */
    private data class Pressed(
        val outcome: ActionOutcome,
        val counts: Counts,
        val gestures: Int,
    )

    /** Taps the label planned on [planned] in [cell]; logs and returns how it went. */
    private suspend fun press(
        cell: Cell,
        planned: ScreenSnapshot,
        what: String,
    ): Pressed {
        val label = planned.label()
        val before = gestureRequests.get()
        val outcome = screen.act(UiAction.Tap(Target.Ref(label.ref), cell.long), planned.id, judged = null)
        val gestures = gestureRequests.get() - before
        val counts = countsAtRest()
        log(
            "$what $cell: tap @${label.ref} on ${planned.id}: ${outcome.status} ${outcome.effect} $counts " +
                "gestures=$gestures",
        )
        return Pressed(outcome, counts, gestures)
    }

    @Test
    fun aPressGoesToTheNearestAncestorTakingItThroughAWrapper() =
        runBlocking<Unit> {
            val failures = ArrayList<String>()
            for (childEnabled in listOf(true, false)) {
                for (cell in cells) {
                    val planned = open(cell.detail, PressActivity.CHILD_ENABLED to childEnabled)
                    val (outcome, counts, gestures) = press(cell, planned, "child enabled=$childEnabled")
                    val expected = Counts.one(child = childEnabled, long = cell.long)
                    if (outcome.status !=
                        ActionOutcome.Status.Ok
                    ) {
                        failures += "$cell child=$childEnabled: ${outcome.status}"
                    }
                    if (counts != expected) failures += "$cell child=$childEnabled: $counts, expected $expected"
                    if (gestures != 0) failures += "$cell child=$childEnabled: $gestures gestures"
                }
            }

            assertEquals(emptyList<String>(), failures)
        }

    @Test
    fun aPressTheScreenGivesToTheChildSinceThePlanIsStaleAndTouchesNothing() =
        runBlocking<Unit> {
            val failures = ArrayList<String>()
            for (cell in cells) {
                val planned = open(cell.detail, PressActivity.CHILD_ENABLED to false)
                context.startActivity(
                    Intent()
                        .setClassName(testPackage, PressActivity::class.java.name)
                        .putExtra(PressActivity.ENABLE_CHILD, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                childEnables()
                val (outcome, counts, gestures) = press(cell, planned, "child enabled since the plan")
                if (outcome.status !=
                    ActionOutcome.Status.StaleRef(StaleReason.MOVED)
                ) {
                    failures += "$cell: ${outcome.status}"
                }
                if (counts != Counts.NONE) failures += "$cell: $counts"
                if (gestures != 0) failures += "$cell: $gestures gestures"
            }

            assertEquals(emptyList<String>(), failures)
        }

    @Test
    fun aPressTheChildRefusesIsNotMadeUpForWithATouch() =
        runBlocking<Unit> {
            val failures = ArrayList<String>()
            for (cell in cells) {
                val planned = open(cell.detail, PressActivity.CHILD_REFUSES to true)
                val (outcome, counts, gestures) = press(cell, planned, "child refuses")
                val reason = (outcome.status as? ActionOutcome.Status.Failed)?.reason
                if (reason?.startsWith("the app refused the") != true) failures += "$cell: ${outcome.status}"
                if (counts != Counts.NONE) failures += "$cell: $counts"
                if (gestures != 0) failures += "$cell: $gestures gestures"
            }

            assertEquals(emptyList<String>(), failures)
        }

    @Test
    fun aTouchAtAPointIsMadeOnlyWhenNothingCameOverItSinceThePlan() =
        runBlocking<Unit> {
            val failures = ArrayList<String>()
            for (detail in SnapshotDetail.entries) {
                for (atPoint in listOf(false, true)) {
                    for (popup in listOf(NO_POPUP, PressActivity.POPUP_BUTTON, PressActivity.POPUP_PLAIN)) {
                        val cell = "$detail ${if (atPoint) "at the point" else "by ref"} popup=$popup"
                        val planned = open(detail, PressActivity.NO_TAKERS to true)
                        if (popup != NO_POPUP) {
                            context.startActivity(
                                Intent()
                                    .setClassName(testPackage, PressActivity::class.java.name)
                                    .putExtra(PressActivity.POPUP, popup)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                            )
                            popupShows()
                        }
                        val label = planned.label()
                        val target = if (atPoint) label.bounds.center() else Target.Ref(label.ref)
                        val before = gestureRequests.get()
                        val outcome = screen.act(UiAction.Tap(target), planned.id, judged = null)
                        val gestures = gestureRequests.get() - before
                        rest()
                        val after = screen.snapshot(SnapshotOptions(detail = SnapshotDetail.FULL))
                        val seen = after.counts() to after.touches()
                        log(
                            "$cell: tap $target on ${planned.id}: ${outcome.status} ${outcome.effect} $seen " +
                                "gestures=$gestures",
                        )
                        val made = popup == NO_POPUP
                        val status =
                            if (made) ActionOutcome.Status.Ok else ActionOutcome.Status.StaleRef(StaleReason.MOVED)
                        val touches =
                            Touches(label = if (made) 1 else 0, popupClicks = 0, popupDowns = 0, popupTouches = 0)
                        if (outcome.status != status) failures += "$cell: ${outcome.status}"
                        if (seen != (Counts.NONE to touches)) failures += "$cell: $seen"
                        if (gestures != (if (made) 1 else 0)) failures += "$cell: $gestures gestures"
                    }
                }
            }

            assertEquals(emptyList<String>(), failures)
        }

    @Test
    fun aTapAtAPointOnTheSoftKeyboardIsNotMade() =
        runBlocking<Unit> {
            // Read only: with a hardware keyboard, the system may show no soft keyboard unless it is 1.
            val withHardKeyboard =
                Settings.Secure.getInt(context.contentResolver, "show_ime_with_hard_keyboard", 0)
            open(SnapshotDetail.FULL, PressActivity.FIELD to true)
            askKeyboard(PressActivity.SHOW_KEYBOARD)
            val keys = if (keyboardTurns(shown = true)) keyboard() else null
            log("soft keyboard: $keys (show_ime_with_hard_keyboard=$withHardKeyboard)")
            assumeTrue("no soft keyboard came up (show_ime_with_hard_keyboard=$withHardKeyboard)", keys != null)
            rest()
            // Planned with the keyboard there: the policy sees the page under it, not its keys.
            val planned = screen.snapshot(SnapshotOptions(detail = SnapshotDetail.FULL))
            val size = checkNotNull(checkNotNull(AgentAccessibility.host.value).displaySize(Display.DEFAULT_DISPLAY))
            val at = checkNotNull(keys)
            val point = Target.Point(at.centerX() * CELLS / size.width, at.centerY() * CELLS / size.height)
            // The pixel the port touches for that point: it must lie where the keyboard takes touches.
            val pixel = DisplayGeometry(size.width, size.height).toPixel(point)
            val onKeys = keyboardRegion()?.contains(pixel.x.toInt(), pixel.y.toInt()) == true
            log("tap $point at pixel (${pixel.x.toInt()},${pixel.y.toInt()}), in the keyboard's region: $onKeys")
            val typed = { shot: ScreenSnapshot ->
                shot.elements.single { it.resourceId == "press_field" }.let { it.name to it.value }
            }

            val before = gestureRequests.get()
            val outcome = screen.act(UiAction.Tap(point), planned.id, judged = null)
            val gestures = gestureRequests.get() - before
            rest()
            val after = screen.snapshot(SnapshotOptions(detail = SnapshotDetail.FULL))
            log(
                "tap $point on the keyboard on ${planned.id}: ${outcome.status} ${outcome.effect} ${typed(after)} " +
                    "gestures=$gestures",
            )

            askKeyboard(PressActivity.HIDE_KEYBOARD)
            val hidden = keyboardTurns(shown = false)
            screen.act(UiAction.Key(SystemKey.BACK), null, judged = null)
            rest()
            val field = "$testPackage:id/press_field"
            val focused =
                checkNotNull(AgentAccessibility.host.value).windowsOn(Display.DEFAULT_DISPLAY).any { window ->
                    window.root?.findAccessibilityNodeInfosByViewId(field)?.any { it.isFocused } == true
                }
            log("after: keyboard hidden=$hidden, field focused=$focused")
            // What the page shows (the status, what the field holds, the page's counts, the touches
            // of the text, and the clean-up), then the dispatch boundary: the pixel lies on the keys,
            // and no gesture was asked for. Each is logged alone, to tell which one a touch would turn.
            val page = listOf(outcome.status, typed(after), after.counts(), after.touches().label, hidden, focused)
            val boundary = listOf(onKeys, gestures)
            val expectedPage =
                listOf(ActionOutcome.Status.StaleRef(StaleReason.KEYBOARD), typed(planned), Counts.NONE, 0, true, false)
            val expectedBoundary = listOf(true, 0)
            log("keyboard cell: page checks ${if (page == expectedPage) "hold" else "fail: $page"}")
            log("keyboard cell: boundary checks ${if (boundary == expectedBoundary) "hold" else "fail: $boundary"}")
            assertEquals(expectedPage + expectedBoundary, page + boundary)
        }

    /** [inner], counting each gesture asked of it in [count] before it is made. */
    private class CountedGestures(
        private val inner: ScreenHost,
        private val count: AtomicInteger,
    ) : ScreenHost by inner {
        override suspend fun dispatchStrokes(
            displayId: Int,
            strokes: List<Stroke>,
        ): GestureAnswer {
            count.incrementAndGet()
            return inner.dispatchStrokes(displayId, strokes)
        }
    }

    companion object {
        private const val TAG = "WP07"

        /** Cells of the 0–999 grid across and down. */
        private const val CELLS = 1000
        private const val NO_POPUP = 0
        private const val CHANGE_TIMEOUT_MS = 5_000L

        /** How long the page shows no change before its counts are read. */
        private const val REST_MS = 1_000L

        private fun log(message: String) {
            Log.i(TAG, message)
        }

        @JvmStatic
        @BeforeClass
        fun connectTheService() = AndroidScreenDeviceTest.connectTheService()

        @JvmStatic
        @AfterClass
        fun leaveTheDeviceAsFound() = AndroidScreenDeviceTest.leaveTheDeviceAsFound()
    }
}
