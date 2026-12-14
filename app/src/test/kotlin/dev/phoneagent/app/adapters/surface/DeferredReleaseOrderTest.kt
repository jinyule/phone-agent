@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * A task closed at a chosen point of its handoff's move, in virtual time: the close is put between
 * two steps of the move by a hook on a dispatcher ([Hooked]) or by a helper call.
 */
@RunWith(AndroidJUnit4::class)
class DeferredReleaseOrderTest {
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val source = FakeSource()

    private suspend fun TestScope.surfacesOn(io: CoroutineDispatcher): Pair<HelperSurfaces, Int> {
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
        source.connect(helper)
        runCurrent()
        val displayId = surfaces.ready(task).displayId
        helper.top[displayId] = ANDROID_TASK
        surfaces.started(task, "com.mail")
        return surfaces to displayId
    }

    @Test
    fun aTakeBackWhoseTaskClosesBeforeItsMoveMovesNothingAndReleasesOnce() =
        runTest {
            val io = Hooked(StandardTestDispatcher(testScheduler))
            val (surfaces, displayId) = surfacesOn(io)
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            // Not on io: the move back's block is queued there; the task is closed before it runs.
            io.beforeTheNextBlock = { launch(start = CoroutineStart.UNDISPATCHED) { surfaces.release(task) } }
            val result = outcome { surfaces.takeBack(ticket) }

            assertEquals(
                "refused the agent display is being released, moves [], released 1, display null",
                "refused ${(result as? ScreenUnavailableException)?.message}, " +
                    "moves ${helper.calls.filter { it == "moveTask $ANDROID_TASK $displayId" }}, " +
                    "released ${helper.released.count { it == displayId }}, display ${surfaces.displayOf(task)}",
            )
        }

    @Test
    fun aReleaseThatEndsOnceAnotherHelperIsConnectedLeavesNoMutesAfterRelease() =
        runTest {
            val io = StandardTestDispatcher(testScheduler)
            val caller = Hooked(StandardTestDispatcher(testScheduler))
            val (surfaces, displayId) = surfacesOn(io)
            // Unmutes are not confirmed: com.mail may stay muted after the release.
            helper.muteAnswer = { _, muted -> if (muted) MuteAnswer.DONE else MuteAnswer.NOT_DONE }
            val replacement = FakeHelperCore(pid = 101)
            helper.onCall = { call ->
                when (call) {
                    // Closed while the app is moved out: the move releases the display when it returns.
                    "moveTask $ANDROID_TASK 0" -> launch(start = CoroutineStart.UNDISPATCHED) { surfaces.release(task) }

                    // Once the release's helper calls are done, before the release records its
                    // mutes: another helper is connected, not followed yet.
                    "releaseDisplay $displayId" -> caller.beforeTheNextBlock = { source.helper = replacement }
                }
            }
            // Read as the hand-out returns, before the change it queued is followed.
            val handing =
                async(caller) {
                    val result = outcome { surfaces.handToUser(task, HandoffKind.LOGIN) }
                    "place unknown ${result is IOException && result !is ScreenUnavailableException}, " +
                        "released ${helper.released.count { it == displayId }}, " +
                        "after release ${surfaces.mutedAfterRelease.value}"
                }

            assertEquals("place unknown true, released 1, after release []", handing.await())
        }

    @Test
    fun aDeferredReleaseWhoseHelperGoesBeforeItRecordsItsMutesCountsThemOnce() =
        runTest {
            val io = StandardTestDispatcher(testScheduler)
            val (surfaces, displayId) = surfacesOn(io)
            // Refused: the app stays on the agent display, com.mail muted.
            helper.move = { _, _ -> false }
            helper.onCall = { call ->
                when (call) {
                    "moveTask $ANDROID_TASK 0" -> launch(start = CoroutineStart.UNDISPATCHED) { surfaces.release(task) }

                    // The helper goes once the display is released. The loss is followed before
                    // the release records the mutes it read: both are queued, the loss first.
                    "releaseDisplay $displayId" -> source.connect(null)
                }
            }
            val result = outcome { surfaces.handToUser(task, HandoffKind.LOGIN) }

            assertEquals(
                "refused true, released 1, lost [], after release [com.mail]",
                "refused ${result is ScreenUnavailableException}, " +
                    "released ${helper.released.count { it == displayId }}, " +
                    "lost ${surfaces.mutedOnLostDisplays.value}, after release ${surfaces.mutedAfterRelease.value}",
            )
        }

    @Test
    fun aDeferredReleaseOfADisplayLostBeforeItsCleanupCountsItsMutesAsLost() =
        runTest {
            val io = StandardTestDispatcher(testScheduler)
            val (surfaces, displayId) = surfacesOn(io)
            helper.move = { _, _ -> false }
            helper.onCall = { call ->
                if (call == "moveTask $ANDROID_TASK 0") {
                    launch(start = CoroutineStart.UNDISPATCHED) { surfaces.release(task) }
                    // Followed before the move's cleanup, which then finds the display gone.
                    source.connect(null)
                }
            }
            val result = outcome { surfaces.handToUser(task, HandoffKind.LOGIN) }

            assertEquals(
                "refused true, released 0, lost [com.mail], after release []",
                "refused ${result is ScreenUnavailableException}, " +
                    "released ${helper.released.count { it == displayId }}, " +
                    "lost ${surfaces.mutedOnLostDisplays.value}, after release ${surfaces.mutedAfterRelease.value}",
            )
        }

    @Test
    fun aDeferredReleaseWhoseRecordAnotherHelperTurnedDownLeavesItsMutesLost() =
        runTest {
            val io = StandardTestDispatcher(testScheduler)
            val caller = Hooked(StandardTestDispatcher(testScheduler))
            val (surfaces, displayId) = surfacesOn(io)
            val old = checkNotNull(surfaces.displayOf(task))
            helper.move = { _, _ -> false }
            val replacement = FakeHelperCore(pid = 101)
            var before = ""
            helper.onCall = { call ->
                when (call) {
                    "moveTask $ANDROID_TASK 0" -> {
                        launch(start = CoroutineStart.UNDISPATCHED) { surfaces.release(task) }
                    }

                    // The helper goes once the display is released, and the loss is followed. Then,
                    // before the release records its mutes, another helper is connected and goes
                    // again just as the release reads it: no follow ever sees it.
                    "releaseDisplay $displayId" -> {
                        source.connect(null)
                        caller.beforeTheNextBlock = {
                            before = "gone ${old.gone}, lost ${surfaces.mutedOnLostDisplays.value}"
                            source.connect(replacement)
                            source.afterNextRead = { source.connect(null) }
                        }
                    }
                }
            }
            val result = async(caller) { outcome { surfaces.handToUser(task, HandoffKind.LOGIN) } }.await()

            assertEquals(
                "gone true, lost []; refused true, released 1, muted true, lost [com.mail], after release []",
                "$before; refused ${result is ScreenUnavailableException}, " +
                    "released ${helper.released.count { it == displayId }}, muted ${helper.muted["com.mail"]}, " +
                    "lost ${surfaces.mutedOnLostDisplays.value}, after release ${surfaces.mutedAfterRelease.value}",
            )
        }

    private companion object {
        const val ANDROID_TASK = 77
    }
}
