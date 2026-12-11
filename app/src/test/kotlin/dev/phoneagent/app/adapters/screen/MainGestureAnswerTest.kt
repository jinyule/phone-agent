package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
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

/**
 * How a gesture on the main display goes by how the system answers it. Completed, it is done.
 * Refused at once, nothing was sent: a last look at the window at its start decides, and the
 * helper makes the touch when that window is the same. Taken and then cancelled, or not answered
 * in time, it may have happened: it is never made again, and the result says so with a read of
 * the screen after it.
 */
@RunWith(AndroidJUnit4::class)
class MainGestureAnswerTest {
    private val host = FakeHost()

    /** The label's center, (500, 250) in 0–999 coordinates. */
    private val center = Target.Point(500, 250)

    private fun label(name: String) = node("android.widget.TextView", Rect(200, 450, 800, 550)) { text = name }

    /** Another app's window over the whole display, holding nothing that takes a touch. */
    private fun popup(): AccessibilityWindowInfo =
        window(node("android.widget.FrameLayout", GEOMETRY.pixels, "com.example.other"), id = 2, layer = 2)

    /**
     * How an action went: its status, the gestures asked of the system, the strokes asked of the
     * helper, and whether the outcome brings a read of the screen after it.
     */
    private data class Acted(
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

    private fun reset() {
        host.gestures.clear()
        injected.clear()
        host.onGesture = {}
        host.gestureAnswer = GestureAnswer.COMPLETED
        host.gestureAnswerMs = 0
    }

    /**
     * Plans a tap on "Delete", then, with [setup] done on the host, taps it at its center
     * ([atPoint]) or by ref, on a port with the helper when [helper].
     */
    private suspend fun TestScope.tap(
        atPoint: Boolean,
        helper: Boolean,
        setup: () -> Unit,
    ): Acted {
        reset()
        val port = mainPort(host, injector = injector.takeIf { helper })
        host.show(node("android.widget.TextView", Rect(0, 100, 1000, 200)) { text = "Welcome" })
        port.snapshot()
        host.show(label("Delete"))
        val shot = port.snapshot()
        setup()
        val target = if (atPoint) center else Target.Ref(shot.elements.single { it.name == "Delete" }.ref)

        val outcome = port.act(UiAction.Tap(target), shot.id, shot.id)
        return Acted(outcome.status, host.gestures.size, injected.size, outcome.after != null)
    }

    /** [tap] at the point and by ref. */
    private suspend fun TestScope.bothWays(
        helper: Boolean = true,
        setup: () -> Unit,
    ): List<Acted> = listOf(true, false).map { tap(it, helper, setup) }

    /** Swipes up across "Delete", with [setup] done on the host, on a port with the helper. */
    private suspend fun TestScope.swipe(setup: () -> Unit): Acted {
        reset()
        val port = mainPort(host, injector = injector)
        host.show(label("Delete"))
        val shot = port.snapshot()
        setup()

        val outcome = port.act(UiAction.Swipe(Target.Point(500, 400), Target.Point(500, 100), 300), shot.id, shot.id)
        return Acted(outcome.status, host.gestures.size, injected.size, outcome.after != null)
    }

    private fun refused() {
        host.gestureAnswer = GestureAnswer.REFUSED
    }

    private fun cancelled() {
        host.gestureAnswer = GestureAnswer.CANCELLED
    }

    private fun late() {
        host.gestureAnswerMs = 60_000
    }

    private fun popupOnGesture() {
        host.onGesture = { host.show(label("Delete"), extra = listOf(popup())) }
    }

    private fun lateResult(what: String) =
        ActionOutcome.Status.Failed(
            "the $what gesture did not end in time, so it may have happened; it was not made again. " +
                "Look at the screen before trying again",
        )

    private fun cancelledResult(what: String) =
        ActionOutcome.Status.Failed(
            "the system cancelled the $what gesture after taking it, so it may have happened; it was not " +
                "made again. Look at the screen before trying again",
        )

    @Test
    fun aCompletedGestureIsDone() =
        runTest {
            assertEquals(List(2) { Acted(ActionOutcome.Status.Ok, 1, 0, true) }, bothWays {})
        }

    @Test
    fun aGestureTheSystemRefusedIsMadeByTheHelperWhenTheWindowThereIsTheSame() =
        runTest {
            assertEquals(List(2) { Acted(ActionOutcome.Status.Ok, 1, 1, true) }, bothWays(setup = ::refused))
        }

    @Test
    fun aGestureTheSystemRefusedIsNotMadeAgainWhenAnotherWindowCameUp() =
        runTest {
            val seen =
                listOf(true, false).flatMap { helper ->
                    bothWays(helper) {
                        refused()
                        popupOnGesture()
                    }
                }

            assertEquals(List(4) { Acted(ActionOutcome.Status.StaleRef(StaleReason.MOVED), 1, 0, false) }, seen)
        }

    @Test
    fun withoutTheHelperAGestureTheSystemRefusedIsNotAccepted() =
        runTest {
            val notAccepted = ActionOutcome.Status.Failed("the tap gesture was not accepted by the system")

            assertEquals(List(2) { Acted(notAccepted, 1, 0, true) }, bothWays(helper = false, setup = ::refused))
        }

    @Test
    fun aGestureCancelledAfterTheSystemTookItMayHaveHappenedAndIsNeverMadeAgain() =
        runTest {
            val unchanged = bothWays(setup = ::cancelled)
            val popupAfter =
                bothWays {
                    cancelled()
                    popupOnGesture()
                }
            val noHelper = bothWays(helper = false, setup = ::cancelled)

            assertEquals(List(6) { Acted(cancelledResult("tap"), 1, 0, true) }, unchanged + popupAfter + noHelper)
        }

    @Test
    fun aGestureNotAnsweredInTimeMayHaveHappenedAndIsNeverMadeAgain() =
        runTest {
            val unchanged = bothWays(setup = ::late)
            val popupAfter =
                bothWays {
                    late()
                    popupOnGesture()
                }
            val noHelper =
                bothWays(helper = false) {
                    late()
                    popupOnGesture()
                }

            assertEquals(List(6) { Acted(lateResult("tap"), 1, 0, true) }, unchanged + popupAfter + noHelper)
        }

    @Test
    fun aGestureNotAnsweredInTimeIsNotMadeAgainOnWhatItBroughtUpInTheSameWindow() =
        runTest {
            // The first press turned "Delete" into "Pay" in the same window: a second one would pay.
            val seen =
                bothWays {
                    late()
                    host.onGesture = { host.show(label("Pay")) }
                }

            assertEquals(List(2) { Acted(lateResult("tap"), 1, 0, true) }, seen)
        }

    @Test
    fun aSwipeGoesByTheSameAnswers() =
        runTest {
            val seen = listOf(::refused, ::cancelled, ::late).map { swipe(it) }

            assertEquals(
                listOf(
                    Acted(ActionOutcome.Status.Ok, 1, 1, true),
                    Acted(cancelledResult("swipe"), 1, 0, true),
                    Acted(lateResult("swipe"), 1, 0, true),
                ),
                seen,
            )
        }
}
