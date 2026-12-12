package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.MoveRig.Companion.CALL_MS
import dev.phoneagent.app.adapters.surface.MoveRig.Companion.TEST_MS
import dev.phoneagent.app.adapters.surface.MoveRig.Companion.rig
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.SurfaceCapability
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The helper goes while an app is being handed out: the display is gone at once, and the move,
 * which owns the display's audio bookkeeping until it returns, reports the mutes it may have left
 * once it returns, while no helper is connected.
 */
@RunWith(AndroidJUnit4::class)
class LostDuringMoveTest {
    @Test(timeout = TEST_MS)
    fun mutesOfADisplayLostDuringItsMoveAreReportedWhenTheMoveReturns() =
        lostDuringHandOut { rig, display, move ->
            val meanwhile = rig.surfaces.mutedOnLostDisplays.value
            assertEquals("not yet: the move still owns them", emptySet<String>(), meanwhile)
            move()
            assertTrue(display.gone)
            assertEquals(setOf("com.mail"), rig.surfaces.mutedOnLostDisplays.value)
        }

    @Test(timeout = TEST_MS)
    fun aMoveThatReturnsOnceAnotherHelperIsConnectedReportsNoLostMutes() =
        lostDuringHandOut { rig, _, move ->
            // Connected, not followed yet: the new helper restores the old mutes from its ledger.
            rig.source.helper = FakeHelperCore(pid = rig.helper.pid + 1)
            move()
            assertEquals(emptySet<String>(), rig.surfaces.mutedOnLostDisplays.value)
        }

    @Test(timeout = TEST_MS)
    fun aDisplayClosedDuringItsMoveIsNotSentAsLostWithItsHelper() =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val display = rig.displayFor(task, ANDROID_TASK)
            val move = rig.gate("moveTask $ANDROID_TASK 0")
            val handing = rig.scope.async { outcome { surfaces.handToUser(task, HandoffKind.LOGIN) } }
            move.awaitEntry()
            assertEquals(Unit, withTimeoutOrNull(CALL_MS) { surfaces.release(task, display) })
            val lost = CopyOnWriteArrayList<TaskId>()
            rig.scope.launch(start = CoroutineStart.UNDISPATCHED) { surfaces.lost.collect { lost += it } }
            rig.disconnect()
            assertTrue(display.gone)

            // Another task's display lost with the next helper marks the end of what was sent.
            val next = FakeHelperCore(pid = rig.helper.pid + 1)
            rig.source.connect(next)
            val probed = withTimeoutOrNull(CALL_MS) { surfaces.capability.first { it is SurfaceCapability.Available } }
            assertNotNull("the next helper is probed", probed)
            surfaces.ready(otherTask)
            rig.disconnect()
            assertTrue(eventually { otherTask in lost })
            assertEquals("only the task that still had its display", listOf(otherTask), lost.toList())

            move.answer()
            withTimeout(CALL_MS) { handing.await() }
        }

    /**
     * com.mail muted on the task's display, whose unmutes the helper does not confirm; the helper
     * goes while the app is handed out. [check] runs once the loss is followed, with what answers
     * the move and waits for the hand-out to end.
     */
    private fun lostDuringHandOut(check: suspend (MoveRig, HeldDisplay, suspend () -> Unit) -> Unit) =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val display = rig.displayFor(task, ANDROID_TASK)
            surfaces.started(task, "com.mail")
            rig.helper.muteAnswer = { _, muted -> if (muted) MuteAnswer.DONE else MuteAnswer.NOT_DONE }
            val move = rig.gate("moveTask $ANDROID_TASK 0")
            val handing = rig.scope.async { outcome { surfaces.handToUser(task, HandoffKind.LOGIN) } }
            move.awaitEntry()
            rig.disconnect()
            check(rig, display) {
                move.answer()
                withTimeout(CALL_MS) { handing.await() }
            }
        }

    private companion object {
        val task = TaskId("moving")
        val otherTask = TaskId("other")
        const val ANDROID_TASK = 77
    }
}
