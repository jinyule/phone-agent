package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.testing.AppGolden
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * Just before a touch is made, after it was checked against the read the action began with, the
 * window it would go to is looked at once more, and again before the helper makes a touch the
 * system refused as a gesture: a window come up over the point in between gets no touch. How
 * each answer of the system goes is pinned in [MainGestureAnswerTest].
 */
@RunWith(AndroidJUnit4::class)
class LastLookTest {
    private val host = FakeHost()

    /** The label's center, (500, 250) in 0–999 coordinates, made at the pixel (500, 501). */
    private val center = Target.Point(500, 250)

    private val label = { node("android.widget.TextView", Rect(200, 450, 800, 550)) { text = "Delete" } }

    /** Another app's window over the whole display, holding nothing that takes a touch. */
    private fun popup(): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels, "com.example.other"), id = 2, layer = 2)

    private fun keyboard(): AccessibilityWindowInfo =
        window(null, id = 3, layer = 3, type = AccessibilityWindowInfo.TYPE_INPUT_METHOD).also {
            shadowOf(it).setBoundsInScreen(Rect(0, 400, 1000, 2000))
        }

    /** A window whose place is not known, over everything. */
    private fun unknown(): AccessibilityWindowInfo =
        window(null, id = 5, layer = 9).also { shadowOf(it).setBoundsInScreen(Rect()) }

    /** The label's window, taking touches only above the point. */
    private fun shrunk(): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels, APP).with(label()), id = 1, layer = 1).also {
            shadowOf(it).setBoundsInScreen(Rect(0, 0, 1000, 400))
        }

    /**
     * How a tap went: its status, the gestures asked of the system, the strokes asked of the
     * helper, and whether the outcome brings a read of the screen after it.
     */
    private data class Tapped(
        val status: ActionOutcome.Status,
        val gestures: Int,
        val injected: Int,
        val readBack: Boolean,
    )

    /** Strokes the helper was asked to make. */
    private val injected = ArrayList<Stroke>()

    private val injector =
        object : InputInjector {
            override suspend fun stroke(
                displayId: Int,
                stroke: Stroke,
            ): Boolean = injected.add(stroke)

            override suspend fun key(
                displayId: Int,
                key: SystemKey,
            ): Boolean = false
        }

    /**
     * Plans a tap on the label, then taps it at the point ([atPoint]) or by ref, with [setup] done
     * on the port's host first, on a port with the helper when [helper].
     */
    private suspend fun TestScope.tap(
        atPoint: Boolean,
        helper: Boolean = true,
        setup: () -> Unit,
    ): Tapped {
        host.gestures.clear()
        injected.clear()
        host.onEvents = {}
        host.onGesture = {}
        host.gestureAnswer = GestureAnswer.COMPLETED
        host.gestureAnswerMs = 0
        val port = mainPort(host, injector = injector.takeIf { helper })
        host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
        port.snapshot()
        host.show(label())
        val shot = port.snapshot()
        setup()
        val target = if (atPoint) center else Target.Ref(shot.elements.single { it.name == "Delete" }.ref)

        val outcome = port.act(UiAction.Tap(target), shot.id, shot.id)
        return Tapped(outcome.status, host.gestures.size, injected.size, outcome.after != null)
    }

    /** Shows [extra] over the label's window the first time the port watches for events, after the check. */
    private fun afterTheCheck(extra: () -> AccessibilityWindowInfo) {
        host.onEvents = {
            host.onEvents = {}
            host.show(label(), extra = listOf(extra()))
        }
    }

    private fun popupAfterTheCheck() = afterTheCheck(::popup)

    /** After the check, the label's window is the same one, its root no longer readable. */
    private fun unreadableAfterTheCheck() {
        host.onEvents = {
            host.onEvents = {}
            host.windows = mapOf(0 to listOf(window(null, id = 1, layer = 1)))
        }
    }

    private fun keyboardAfterTheCheck() = afterTheCheck(::keyboard)

    /** The system refuses the gesture: nothing was sent. */
    private fun refused() {
        host.gestureAnswer = GestureAnswer.REFUSED
    }

    /** The system refuses the gesture, after which another app's window lies over the point. */
    private fun refusedThenPopup() {
        refused()
        host.onGesture = { host.show(label(), extra = listOf(popup())) }
    }

    /** The system takes the gesture, then cancels it. */
    private fun cancelled() {
        host.gestureAnswer = GestureAnswer.CANCELLED
    }

    /** The gesture is not answered within its time. */
    private fun late() {
        host.gestureAnswerMs = 60_000
    }

    private fun describe(status: ActionOutcome.Status): String =
        when (status) {
            ActionOutcome.Status.Ok -> "ok"
            is ActionOutcome.Status.Failed -> "failed: ${status.reason}"
            is ActionOutcome.Status.Refused -> "refused: ${status.reason}"
            ActionOutcome.Status.OwnApp -> "own app"
            is ActionOutcome.Status.StaleRef -> "stale: ${status.reason}"
            is ActionOutcome.Status.LaunchRefused -> "launch refused: ${status.reason}"
        }

    @Test
    fun aWindowComingUpAfterTheCheckGetsNoTouch() =
        runTest {
            val seen = listOf(true, false).map { tap(it, setup = ::popupAfterTheCheck) }

            assertEquals(List(2) { Tapped(ActionOutcome.Status.StaleRef(StaleReason.MOVED), 0, 0, false) }, seen)
        }

    @Test
    fun theKeyboardComingUpAfterTheCheckGetsNoTouch() =
        runTest {
            val seen = listOf(true, false).map { tap(it, setup = ::keyboardAfterTheCheck) }

            assertEquals(List(2) { Tapped(ActionOutcome.Status.StaleRef(StaleReason.KEYBOARD), 0, 0, false) }, seen)
        }

    @Test
    fun aWindowWhosePlaceIsNotKnownComingUpAfterTheCheckGetsNoTouch() =
        runTest {
            val seen = listOf(true, false).map { tap(it, setup = { afterTheCheck(::unknown) }) }

            assertEquals(List(2) { Tapped(ActionOutcome.Status.StaleRef(StaleReason.MOVED), 0, 0, false) }, seen)
        }

    @Test
    fun theSameWindowWhoseRootCanNoLongerBeReadAfterTheCheckGetsNoTouch() =
        runTest {
            val seen = listOf(true, false).map { tap(it, setup = ::unreadableAfterTheCheck) }

            assertEquals(List(2) { Tapped(ActionOutcome.Status.StaleRef(StaleReason.COVERED), 0, 0, false) }, seen)
        }

    @Test
    fun aPointNoWindowTakesAnyMoreAfterTheCheckGetsNoTouch() =
        runTest {
            val seen =
                listOf(true, false).map {
                    tap(it) {
                        host.onEvents = {
                            host.onEvents = {}
                            host.windows = mapOf(0 to listOf(shrunk()))
                        }
                    }
                }

            assertEquals(List(2) { Tapped(ActionOutcome.Status.StaleRef(StaleReason.MOVED), 0, 0, false) }, seen)
        }

    @Test
    fun theHelperMakesNoTouchAfterARefusedGestureWhenAWindowWhosePlaceIsNotKnownCameUp() =
        runTest {
            val seen =
                listOf(true, false).map {
                    tap(it) {
                        refused()
                        host.onGesture = { host.show(label(), extra = listOf(unknown())) }
                    }
                }

            assertEquals(List(2) { Tapped(ActionOutcome.Status.StaleRef(StaleReason.MOVED), 1, 0, false) }, seen)
        }

    /**
     * What the model is told for each, as a tap at a point gives it; core's goldens pin how a tool
     * result frames it.
     */
    @Test
    fun theReasonsGivenMatchTheirGolden() =
        runTest {
            val cases =
                listOf(
                    Triple("another app's window comes up after the check", true, ::popupAfterTheCheck),
                    Triple("the keyboard comes up after the check", true, ::keyboardAfterTheCheck),
                    Triple("the window's root can no longer be read after the check", true, ::unreadableAfterTheCheck),
                    Triple(
                        "the system refuses the gesture and another app's window comes up",
                        true,
                        ::refusedThenPopup,
                    ),
                    Triple("the system refuses the gesture and there is no helper", false, ::refused),
                    Triple("the system takes the gesture, then cancels it", true, ::cancelled),
                    Triple("the gesture is not answered in time", true, ::late),
                )
            val lines =
                cases.map { (what, helper, setup) ->
                    "tap a point; $what: ${describe(tap(atPoint = true, helper, setup).status)}"
                }

            AppGolden.assertMatches("main-display/last-look.expected.txt", lines.joinToString("\n"))
        }
}
