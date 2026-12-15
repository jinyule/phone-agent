package dev.phoneagent.app.adapters.screen

import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionCheck
import dev.phoneagent.core.ports.ActionOutcome
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.SystemKey
import dev.phoneagent.core.ports.Target
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * `ScreenPort.staleBeforeCheck` of the Android port: the reason `act` gives an action as stale
 * before it asks its check, found by the same steps, without registering a snapshot or touching
 * the device.
 */
@RunWith(AndroidJUnit4::class)
class StaleBeforeCheckTest {
    /** What the port foresaw and what `act` then did, on one shape of a chat read in part. */
    private data class Seen(
        val foreseen: StaleReason?,
        val acted: ActionOutcome.Status,
        val registered: Boolean,
        val touchedBefore: Int,
    )

    @Test
    fun onAWindowReadInPartItForeseesWhatActDoes() =
        runTest {
            val seen =
                listOf(false to true, false to false, true to true, true to false).associate { (inRow, byRef) ->
                    "${if (inRow) "in a row" else "outside lists"}, ${if (byRef) "by ref" else "at a point"}" to
                        seen(inRow, byRef)
                }
            val stale = { reason: StaleReason -> ActionOutcome.Status.StaleRef(reason) }
            assertEquals(
                mapOf(
                    "outside lists, by ref" to Seen(StaleReason.UNRELIABLE, stale(StaleReason.UNRELIABLE), false, 0),
                    "outside lists, at a point" to Seen(StaleReason.MOVED, stale(StaleReason.MOVED), false, 0),
                    "in a row, by ref" to Seen(null, ActionOutcome.Status.Ok, false, 0),
                    "in a row, at a point" to Seen(StaleReason.COVERED, stale(StaleReason.COVERED), false, 0),
                ),
                seen,
            )
        }

    @Test
    fun aRefPlannedOnAForgottenScreenIsForeseenStale() =
        runTest {
            val host = FakeHost()
            host.show(button("发送", Rect(850, 1850, 990, 1950)))
            val port = mainPort(host)
            val tap =
                UiAction.Tap(
                    Target.Ref(
                        port
                            .snapshot()
                            .elements
                            .single()
                            .ref,
                    ),
                )

            assertEquals(StaleReason.FORGOTTEN, port.staleBeforeCheck(tap, SnapshotId("s99"), null))
        }

    @Test
    fun anActionItWouldMakeOrEndOtherwiseIsNotForeseenStale() =
        runTest {
            val host = FakeHost()
            val send = button("发送", Rect(850, 1850, 990, 1950))
            val field =
                node("android.widget.EditText", Rect(50, 1850, 800, 1950)) {
                    isEditable = true
                    isFocused = true
                }
            host.show(field, send)
            val port = mainPort(host)
            val screen = port.snapshot()
            val sendRef = screen.elements.single { it.name == "发送" }.ref
            val fieldRef = screen.elements.single { it.ref != sendRef }.ref
            val foreseen =
                listOf(
                    // Made.
                    UiAction.Tap(Target.Ref(sendRef)) to screen.id,
                    UiAction.Type(Target.Ref(fieldRef), "明天见", submit = true) to screen.id,
                    UiAction.Key(SystemKey.BACK) to null,
                    // Invalid: a ref without its screen.
                    UiAction.Tap(Target.Ref(sendRef)) to null,
                    // Not supported here.
                    UiAction.SetWheel(Target.Ref(sendRef), "1") to screen.id,
                ).map { (action, on) -> port.staleBeforeCheck(action, on, on) }

            assertEquals(List(5) { null }, foreseen)
            assertEquals(0, host.gestures.size)
            assertEquals(0, send.log.ids.size)
        }

    @Test
    fun anActionOnThisAppsOwnUiIsNotForeseenStale() =
        runTest {
            val host = FakeHost()
            host.show(button("设置", Rect(850, 1850, 990, 1950), pkg = OWN), pkg = OWN)
            val port = mainPort(host)
            val screen = port.snapshot()

            val center =
                screen.elements
                    .single()
                    .bounds
                    .center()

            assertNull(port.staleBeforeCheck(UiAction.Tap(center), screen.id, screen.id))
            assertNull(port.staleBeforeCheck(UiAction.Key(SystemKey.BACK), null, null))
        }

    /**
     * On the chat of [partlyReadChat]: what the port foresees for the send pressed by ref or at its
     * center, planned and judged on the first snapshot; whether that registered a snapshot; what
     * it touched; and what `act` then does.
     */
    private suspend fun TestScope.seen(
        inRow: Boolean,
        byRef: Boolean,
    ): Seen {
        val host = FakeHost()
        val send = host.partlyReadChat(inRow)
        val port = mainPort(host)
        val planned = port.snapshot()
        val element = planned.elements.first { it.name == "发送" }
        val action = if (byRef) UiAction.Tap(Target.Ref(element.ref)) else UiAction.Tap(element.bounds.center())
        val foreseen = port.staleBeforeCheck(action, planned.id, planned.id)
        val registered = port.deviceChecks.topWindowOf(SnapshotId("s2")) != null
        val touched = host.gestures.size + send.log.ids.size
        val acted = port.act(action, planned.id, planned.id, ActionCheck.UNCHECKED)
        return Seen(foreseen, acted.status, registered, touched)
    }
}
