package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.Direction
import dev.phoneagent.core.ports.ScreenFlag
import dev.phoneagent.core.ports.ScreenSnapshot
import dev.phoneagent.core.ports.SnapshotDetail
import dev.phoneagent.core.ports.SnapshotOptions
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

/**
 * `ScreenPort.act`'s check: asked once, on the read the action is made on, registered as a
 * snapshot, after every check of the port and before anything reaches the device; an action it
 * does not let through touches nothing and shows that read.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [FocusShadow::class])
class ActionCheckTest {
    private val host = FakeHost()
    private val box = Rect(200, 550, 800, 650)

    @After
    fun noFocus() {
        FocusShadow.focused = null
    }

    /** Answers [answer], keeping each read it was asked on and what the device had done by then. */
    private class Recording(
        private val host: FakeHost,
        private val answer: Boolean,
        private val done: () -> Int = { 0 },
    ) : ActionCheck {
        val reads = ArrayList<ScreenSnapshot>()
        val doneBefore = ArrayList<Int>()

        override suspend fun proceed(read: ScreenSnapshot): Boolean {
            reads += read
            doneBefore += host.gestures.size + host.globalActions.size + done()
            return answer
        }
    }

    private suspend fun TestScope.planned(
        detail: SnapshotDetail = SnapshotDetail.BRIEF,
    ): Pair<AndroidScreen, ScreenSnapshot> {
        val port = mainPort(host)
        return port to port.snapshot(SnapshotOptions(detail = detail))
    }

    @Test
    fun aTapAtAPointIsMadeOnlyAfterTheCheckLetItThroughOnTheReadItIsMadeOn() =
        runTest(timeout = 30.seconds) {
            for (detail in SnapshotDetail.entries) {
                host.gestures.clear()
                host.show(button("Go", box))
                val (port, planned) = planned(detail)
                val check = Recording(host, answer = true)

                val outcome = port.act(UiAction.Tap(Target.Point(500, 300)), planned.id, planned.id, check)

                assertEquals(ActionOutcome.Status.Ok, outcome.status)
                assertEquals(1, host.gestures.size)
                val read = check.reads.single()
                assertEquals("nothing reached the device before the check", listOf(0), check.doneBefore)
                assertNotEquals("the read is a snapshot of its own", planned.id, read.id)
                assertEquals(detail, read.detail)
                assertEquals("refs carried from the planned screen", planned.elements, read.elements)
                assertEquals(planned.touch, read.touch)
                assertNotEquals("the screen after is read after the action", read.id, outcome.after?.id)
            }
        }

    @Test
    fun anActionTheCheckDoesNotLetThroughTouchesNothingAndShowsTheReadItWasJudgedOn() =
        runTest(timeout = 30.seconds) {
            host.show(button("Go", box))
            val (port, planned) = planned()
            val check = Recording(host, answer = false)

            val outcome = port.act(UiAction.Tap(Target.Point(500, 300)), planned.id, planned.id, check)

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.REJUDGED), outcome.status)
            assertEquals(ActionOutcome.Effect.UNKNOWN, outcome.effect)
            assertTrue(host.gestures.isEmpty())
            assertEquals(check.reads.single(), outcome.after)
            assertNull(outcome.diff)
            // The read is one of the port's snapshots: an action may be planned on it.
            val on = outcome.after?.id
            val again = port.act(UiAction.Tap(Target.Point(500, 300)), on, on, ActionCheck.UNCHECKED)
            assertEquals(ActionOutcome.Status.Ok, again.status)
        }

    /** A button, a text field holding input focus and a list shown afresh, nothing done on the display yet. */
    private class Display(
        host: FakeHost,
    ) {
        val go = button("Go", Rect(200, 550, 800, 650), viewId = "go")
        val field =
            node("android.widget.EditText", Rect(100, 900, 900, 1000)) {
                text = "draft"
                isEditable = true
                isFocused = true
                viewIdResourceName = "$APP:id/field"
                addAction(AccessibilityAction.ACTION_IME_ENTER)
            }
        val list =
            node("androidx.recyclerview.widget.RecyclerView", Rect(0, 1100, 1000, 1900)) {
                isScrollable = true
                addAction(AccessibilityAction.ACTION_SCROLL_DOWN)
                viewIdResourceName = "$APP:id/list"
            }.with(node("android.widget.TextView", Rect(0, 1100, 1000, 1200)) { text = "row" })

        init {
            host.gestures.clear()
            host.globalActions.clear()
            host.show(go, field, list)
            FocusShadow.focused = field
        }

        /** Actions on the nodes. */
        fun nodeActions(): Int = go.log.actions.size + field.log.actions.size + list.log.actions.size
    }

    @Test
    fun everyKindOfActionIsCheckedOnceBeforeAnythingIsDoneAndNotDoneWhenRefused() =
        runTest(timeout = 60.seconds) {
            for (answer in listOf(true, false)) {
                val display = Display(host)
                val (port, planned) = planned()
                val nodeActions = display::nodeActions
                val actions =
                    listOf(
                        UiAction.Tap(Target.Ref(planned.ref("Go"))),
                        UiAction.Tap(Target.Ref(planned.ref("Go")), long = true),
                        UiAction.Type(Target.Ref(planned.elements.single { it.resourceId == "field" }.ref), "text"),
                        UiAction.Tap(Target.Point(500, 300)),
                        UiAction.Tap(Target.Point(500, 300), long = true),
                        UiAction.Type(Target.Point(500, 475), "text"),
                        UiAction.Type(null, "text"),
                        UiAction.Scroll(null, Direction.DOWN),
                        UiAction.Swipe(Target.Point(500, 700), Target.Point(500, 300), 300),
                        UiAction.Key(SystemKey.BACK),
                        UiAction.Key(SystemKey.ENTER),
                    )
                for (action in actions) {
                    val before = host.gestures.size + host.globalActions.size + nodeActions()
                    val check = Recording(host, answer, nodeActions)
                    // Planned on the latest screen, as the runtime has it; by ref on the first one,
                    // which the port still remembers for the actions by ref, made first.
                    val latest = port.snapshot()
                    val on = if (targetOf(action) is Target.Ref) planned.id else latest.id
                    port.act(action, on, on, check)
                    assertEquals("$action, check asked once", 1, check.reads.size)
                    assertEquals("$action, nothing done before the check", listOf(before), check.doneBefore)
                    val after = host.gestures.size + host.globalActions.size + nodeActions()
                    if (!answer) assertEquals("$action refused: nothing done", before, after)
                    if (answer) assertTrue("$action let through: done", after > before)
                }
            }
        }

    /**
     * Each of five kinds of action, on a fresh [Display], cancelled while its check runs: the check
     * is asked once, then the call of `act` ends by the cancellation, nothing done on the display.
     */
    private suspend fun TestScope.cancelledWhileChecked(check: ActionCheck) {
        val kinds =
            listOf<(ScreenSnapshot) -> UiAction>(
                { UiAction.Key(SystemKey.BACK) },
                { UiAction.Tap(Target.Point(500, 300)) },
                { UiAction.Tap(Target.Ref(it.ref("Go"))) },
                { planned ->
                    UiAction.Type(Target.Ref(planned.elements.single { it.resourceId == "field" }.ref), "text")
                },
                { UiAction.Scroll(null, Direction.DOWN) },
            )
        val seen =
            kinds.map { kind ->
                val display = Display(host)
                val (port, planned) = planned()
                val action = kind(planned)
                var asked = 0
                var returned = false
                val job =
                    launch {
                        port.act(action, planned.id, planned.id) { read ->
                            asked++
                            check.proceed(read)
                        }
                        returned = true
                    }
                job.join()
                val done = host.gestures.size + host.globalActions.size + display.nodeActions()
                "$action: asked $asked, cancelled ${job.isCancelled && !returned}, done $done"
            }

        assertEquals(seen.map { it.substringBefore(':') + ": asked 1, cancelled true, done 0" }, seen)
    }

    @Test
    fun anActionCancelledWhileItsCheckRanTouchesNothingThoughTheCheckLetsItThrough() =
        runTest(timeout = 60.seconds) {
            cancelledWhileChecked {
                currentCoroutineContext().cancel()
                true
            }
        }

    @Test
    fun aCheckThatThrowsTheCancellationLeavesTheDeviceUntouched() =
        runTest(timeout = 60.seconds) {
            cancelledWhileChecked { throw CancellationException("stopped") }
        }

    @Test
    fun aStaleActionIsNotCheckedAndRegistersNoSnapshot() =
        runTest(timeout = 30.seconds) {
            host.show(button("Go", box))
            val (port, planned) = planned()
            host.show(button("Pay", box))
            val check = Recording(host, answer = true)

            val byPoint = port.act(UiAction.Tap(Target.Point(500, 300)), planned.id, planned.id, check)
            val byRef = port.act(UiAction.Tap(Target.Ref(planned.ref("Go"))), planned.id, planned.id, check)

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.MOVED), byPoint.status)
            assertTrue(byRef.status is ActionOutcome.Status.StaleRef)
            assertTrue(check.reads.isEmpty())
            assertEquals("no snapshot id was taken", SnapshotId("s2"), port.snapshot().id)
        }

    @Test
    fun theReadCarriesWhatAWholeReadSaysOfTheDisplay() =
        runTest(timeout = 30.seconds) {
            val keyboard =
                window(null, id = 9, layer = 9, type = AccessibilityWindowInfo.TYPE_INPUT_METHOD).also {
                    shadowOf(it).setBoundsInScreen(Rect(0, 1500, 1000, 2000))
                }
            host.show(button("Go", box), extra = listOf(keyboard))
            val (port, planned) = planned()
            val check = Recording(host, answer = false)

            port.act(UiAction.Tap(Target.Point(500, 300)), planned.id, planned.id, check)

            assertEquals(setOf(ScreenFlag.KEYBOARD), check.reads.single().flags)
            assertEquals(APP, check.reads.single().pkg)
        }

    @Test
    fun aRefTheReadWouldNumberOtherwiseIsMovedUncheckedAndRegistersNothing() =
        runTest(timeout = 30.seconds) {
            val title = { said: String -> node("android.widget.TextView", Rect(100, 100, 900, 170)) { text = said } }
            host.show(title("Cart"), button("Go", box))
            val (port, planned) = planned()
            // A later screen whose window text differs gives the button another ref ...
            host.show(title("Checkout"), button("Go", box))
            val later = port.snapshot()
            assertNotEquals(planned.ref("Go"), later.ref("Go"))
            // ... and the display back as planned: the planned ref is found again, but the read
            // carries refs from that later screen, where it is another.
            host.show(title("Cart"), button("Go", box))
            val check = Recording(host, answer = true)

            val outcome = port.act(UiAction.Tap(Target.Ref(planned.ref("Go"))), planned.id, planned.id, check)

            assertEquals(ActionOutcome.Status.StaleRef(StaleReason.MOVED), outcome.status)
            assertTrue(check.reads.isEmpty())
            assertTrue(host.gestures.isEmpty())
            assertEquals("no snapshot id was taken", SnapshotId("s3"), port.snapshot().id)
        }

    @Test
    fun aCheckThatThrowsLeavesTheDeviceUntouched() =
        runTest(timeout = 30.seconds) {
            host.show(button("Go", box))
            val (port, planned) = planned()
            var thrown = false
            try {
                port.act(UiAction.Tap(Target.Point(500, 300)), planned.id, planned.id) { throw LogGone() }
            } catch (expected: LogGone) {
                thrown = true
            }
            assertTrue(thrown)
            assertTrue(host.gestures.isEmpty())
        }
}

/** The ref of the element of this snapshot named [name]. */
private fun ScreenSnapshot.ref(name: String) = elements.single { it.name == name }.ref

/** What the check of [ActionCheckTest.aCheckThatThrowsLeavesTheDeviceUntouched] throws. */
private class LogGone : Exception("the log is gone")
