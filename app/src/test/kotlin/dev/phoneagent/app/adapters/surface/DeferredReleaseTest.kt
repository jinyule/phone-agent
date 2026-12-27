package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.surface.MoveRig.Companion.CALL_MS
import dev.phoneagent.app.adapters.surface.MoveRig.Companion.TEST_MS
import dev.phoneagent.app.adapters.surface.MoveRig.Companion.rig
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * A task closed while its app is moved between displays: closing returns at once, and the move's
 * own cleanup gives the display back once, after the move; the task lease is held until then.
 * Closing again, an old plan's release and the move's own checks change nothing meanwhile.
 */
@RunWith(AndroidJUnit4::class)
class DeferredReleaseTest {
    @Test(timeout = TEST_MS)
    fun closingTheTaskWhileItsAppIsHandedOutReleasesOnceAfterTheMove() =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val display = rig.displayFor(task, ANDROID_TASK)
            surfaces.started(task, "com.mail")
            val move = rig.gate("moveTask $ANDROID_TASK 0")
            val handing = rig.scope.async { outcome { surfaces.handToUser(task, HandoffKind.LOGIN) } }
            move.awaitEntry()

            surfaces.shownOnMain("com.mail", at = 1)
            assertEquals("not forgotten while the app is being moved", listOf("com.mail"), display.mutes())
            repeat(2) {
                val closed = withTimeoutOrNull(CALL_MS) { surfaces.release(task, display) }
                assertEquals("closing returns at once", Unit, closed)
            }
            assertEquals(Unit, withTimeoutOrNull(CALL_MS) { surfaces.release(task) })
            assertFalse(display.displayId in rig.helper.released)
            assertEquals(
                SurfaceAllocation.Unavailable(
                    SurfaceUnavailableReason.CREATE_FAILED,
                    "the task's display is being released",
                ),
                withTimeoutOrNull(CALL_MS) { surfaces.agentDisplay(task) },
            )
            assertFalse("the task's screen calls are refused", rig.leaseFree(task))

            move.answer()
            val result = withTimeout(CALL_MS) { handing.await() }
            assertPlaceUnknown("the agent display went away while the app was handed out", result)
            assertEquals(1, rig.count("releaseDisplay ${display.displayId}"))
            assertEquals(false, rig.helper.muted["com.mail"])
            assertEquals(emptySet<String>(), surfaces.mutedAfterRelease.value)
            assertTrue(rig.leaseFree(task))
            assertTrue(withTimeoutOrNull(CALL_MS) { surfaces.agentDisplay(otherTask) } is SurfaceAllocation.Ready)
        }

    @Test(timeout = TEST_MS)
    fun aSecondCloseDuringTheDeferredReleaseDoesNotReleaseAgain() =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val display = rig.displayFor(task, ANDROID_TASK)
            val move = rig.gate("moveTask $ANDROID_TASK 0")
            val release = rig.gate("releaseDisplay ${display.displayId}")
            val handing = rig.scope.async { outcome { surfaces.handToUser(task, HandoffKind.LOGIN) } }
            move.awaitEntry()
            assertEquals(Unit, withTimeoutOrNull(CALL_MS) { surfaces.release(task, display) })
            move.answer()
            release.awaitEntry()

            val again = rig.scope.async { surfaces.release(task, display) }
            assertEquals("the second close returns at once", Unit, withTimeoutOrNull(CALL_MS) { again.await() })
            release.answer()
            withTimeout(CALL_MS) { handing.await() }
            assertEquals(1, rig.count("releaseDisplay ${display.displayId}"))
        }

    @Test(timeout = TEST_MS)
    fun aTakeBackClosedMeanwhileKeepsTheTaskLeaseUntilTheDisplayIsReleased() =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val display = rig.displayFor(task, ANDROID_TASK)
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            val move = rig.gate("moveTask $ANDROID_TASK ${display.displayId}")
            val release = rig.gate("releaseDisplay ${display.displayId}")
            val taking = rig.scope.async { outcome { surfaces.takeBack(ticket) } }
            move.awaitEntry()
            assertFalse("the take-back holds the task lease while it moves", rig.leaseFree(task))
            assertEquals(Unit, withTimeoutOrNull(CALL_MS) { surfaces.release(task, display) })
            move.answer()
            release.awaitEntry()
            assertFalse("the take-back holds the task lease while the display is released", rig.leaseFree(task))

            release.answer()
            val result = withTimeout(CALL_MS) { taking.await() }
            assertPlaceUnknown("the agent display went away while the app was taken back", result)
            assertEquals(1, rig.count("releaseDisplay ${display.displayId}"))
            assertTrue(rig.leaseFree(task))
        }

    @Test(timeout = TEST_MS)
    fun anOldPlansReleaseLeavesTheTasksNewDisplay() =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val old = rig.displayFor(task, ANDROID_TASK)
            val next = FakeHelperCore(pid = rig.helper.pid).apply { nextDisplay = old.displayId + 20 }
            rig.source.connect(next)
            assertTrue("the old display goes with its helper", eventually { old.gone })
            val made =
                withTimeoutOrNull(CALL_MS) {
                    while (surfaces.agentDisplay(task) !is SurfaceAllocation.Ready) delay(MoveRig.POLL_MS)
                    true
                }
            assertNotNull("the task gets a display of the new helper", made)
            val fresh = checkNotNull(surfaces.displayOf(task))

            assertEquals(Unit, withTimeoutOrNull(CALL_MS) { surfaces.release(task, old) })
            assertTrue("the new display is still the task's", fresh === surfaces.displayOf(task))
            assertFalse(fresh.displayId in next.released)
        }

    @Test(timeout = TEST_MS)
    fun aRefusedTakeBackHoldsTheTaskLeaseUntilItsCloseReturns() =
        rig(maxDisplays = 1) { rig ->
            val surfaces = rig.surfaces
            val display = rig.displayFor(task, ANDROID_TASK)
            rig.helper.packagesOf[ANDROID_TASK] = listOf("com.mail")
            surfaces.started(task, "com.mail")
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            // Stands in for a screen call of the task in flight.
            val call = surfaces.taskLease(task)
            assertTrue(call.take())
            val refused = withTimeoutOrNull(CALL_MS) { outcome { surfaces.takeBack(ticket) } }
            assertEquals(
                "the task's screen is in use by another call",
                (refused as? ScreenUnavailableException)?.message,
            )
            assertEquals("open until the screen call returns", ANDROID_TASK, display.handed)
            val close = rig.gate("taskOnTop ${display.displayId}")

            call.give()
            assertFalse("the close of the handoff holds the lease from the moment it is given", rig.leaseFree(task))
            close.awaitEntry()
            assertFalse(rig.leaseFree(task))
            close.answer()
            assertTrue("closed", eventually { display.handed == null })
            assertEquals("forgotten as for an app the user keeps", emptyList<String>(), display.mutes())
            assertTrue(eventually { rig.leaseFree(task) })
        }

    private fun assertPlaceUnknown(
        message: String,
        result: Any?,
    ) {
        assertTrue("the place is unknown: $result", result is IOException && result !is ScreenUnavailableException)
        assertEquals(message, (result as IOException).message)
    }

    private companion object {
        val task = TaskId("moving")
        val otherTask = TaskId("other")
        const val ANDROID_TASK = 77
    }
}
