package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.task.DisplayPlanner
import dev.phoneagent.app.task.SurfacePlan
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BlockedHandoffTest {
    @Test(timeout = TEST_MS)
    fun anotherTaskCanMakeAndReleaseItsDisplayWhileAnAppIsBeingHandedOut() =
        duringMove(maxDisplays = 2, takingBack = false) { move ->
            val other = withTimeoutOrNull(CALL_MS) { move.surfaces.agentDisplay(otherTask) }
            assertTrue("another task gets a display while the move is still blocked", other is SurfaceAllocation.Ready)

            val released =
                withTimeoutOrNull(CALL_MS) {
                    move.surfaces.release(otherTask)
                    true
                }
            assertEquals("another task can release while the move is still blocked", true, released)
        }

    @Test(timeout = TEST_MS)
    fun anotherTaskCanReleaseItsDisplayWhileAnAppIsBeingTakenBack() =
        duringMove(maxDisplays = 2, takingBack = true, withOtherDisplay = true) { move ->
            val released =
                withTimeoutOrNull(CALL_MS) {
                    move.surfaces.release(otherTask)
                    true
                }
            assertEquals("another task can release while take-back is still blocked", true, released)
            assertFalse(otherTask in move.surfaces.holders)
        }

    @Test(timeout = TEST_MS)
    fun closingTheMovingTaskLeavesACapacityResultUntilItsDisplayCanBeReleased() =
        duringMove(maxDisplays = 1, takingBack = true) { move ->
            val closing = move.scope.async { move.plan.release() }
            val closed = withTimeoutOrNull(CALL_MS) { closing.await() }
            assertEquals("closing the task does not wait for the move", Unit, closed)
            assertFalse(move.plan.held.displayId in move.helper.released)

            val allocation = withTimeoutOrNull(CALL_MS) { move.surfaces.agentDisplay(otherTask) }
            assertEquals(LIMIT_REACHED, allocation)
            val plan = withTimeoutOrNull(CALL_MS) { move.planner.plan(otherTask) }
            assertEquals(SurfacePlan.Main(SurfaceUnavailableReason.CREATE_FAILED), plan)

            move.answer.countDown()
            withTimeout(CALL_MS) { move.finished.join() }
            assertEquals(1, move.helper.released.count { it == move.plan.held.displayId })
            assertTrue(move.surfaces.agentDisplay(otherTask) is SurfaceAllocation.Ready)
        }

    @Test(timeout = TEST_MS)
    fun aSecondHandoffIsRefusedBeforeTheFirstMoveAnswers() =
        duringMove(maxDisplays = 2, takingBack = false, withOtherDisplay = true) { secondHandoffRefused(it) }

    @Test(timeout = TEST_MS)
    fun aSecondHandoffIsRefusedWhileTheFirstAsksWhichAppIsOnTop() =
        duringMove(
            maxDisplays = 2,
            takingBack = false,
            withOtherDisplay = true,
            stuck = Stuck.ASKING,
        ) { secondHandoffRefused(it) }

    private suspend fun secondHandoffRefused(move: BlockedMove) {
        val other = checkNotNull(move.surfaces.displayOf(otherTask))
        move.helper.top[other.displayId] = ANDROID_TASK + 1
        val refused =
            withTimeoutOrNull(CALL_MS) {
                try {
                    move.surfaces.handToUser(otherTask, HandoffKind.LOGIN)
                    false
                } catch (busy: ScreenUnavailableException) {
                    busy.message == "another app is with the user; one handoff at a time"
                }
            }
        assertEquals("the in-flight move already owns the handoff", true, refused)
        assertFalse(move.helper.calls.any { it.startsWith("moveTask ${ANDROID_TASK + 1} ") })
    }

    @Test(timeout = TEST_MS)
    fun closingTheTaskWhileItsHandOutAsksWhichAppIsOnTopMovesNothingAndReleasesOnce() =
        duringMove(maxDisplays = 1, takingBack = false, stuck = Stuck.ASKING) { move ->
            val closing = move.scope.async { move.plan.release() }
            val closed = withTimeoutOrNull(CALL_MS) { closing.await() }
            assertEquals("closing the task does not wait for the helper", Unit, closed)
            assertFalse(
                "the display is not released while the hand-out still asks",
                move.plan.held.displayId in move.helper.released,
            )
            assertEquals(LIMIT_REACHED, withTimeoutOrNull(CALL_MS) { move.surfaces.agentDisplay(otherTask) })

            move.answer.countDown()
            val result = withTimeout(CALL_MS) { outcome { move.finished.await() } }
            assertEquals(
                "the agent display went away before handoff",
                (result as? ScreenUnavailableException)?.message,
            )
            assertFalse(
                "nothing is moved off a display being released",
                move.helper.calls.any { it.startsWith("moveTask ") },
            )
            assertEquals(1, move.helper.released.count { it == move.plan.held.displayId })
            assertTrue(move.surfaces.agentDisplay(otherTask) is SurfaceAllocation.Ready)
        }

    @Test(timeout = TEST_MS)
    fun aRepeatedTakeBackOfATicketBeingMovedBackLeavesThePlaceUnknown() =
        duringMove(maxDisplays = 1, takingBack = true) { move ->
            val ticket = checkNotNull(move.ticket)
            val again = withTimeoutOrNull(CALL_MS) { outcome { move.surfaces.takeBack(ticket) } }
            assertTrue("the place is unknown: $again", again is IOException && again !is ScreenUnavailableException)
            assertEquals("the app is already being moved; its place is unknown", (again as IOException).message)

            move.answer.countDown()
            withTimeout(CALL_MS) { move.finished.await() }
            assertEquals(null, move.plan.held.handed)
        }

    @Test(timeout = TEST_MS)
    fun aTicketThatIsNotOpenIsRefusedWhileItsTaskHandsAnAppOut() =
        duringMove(maxDisplays = 1, takingBack = false) { move ->
            val stale = HandoffTicket(task, HandoffKind.LOGIN, move.plan.held.ref, "${ANDROID_TASK + 1}")
            val refused = withTimeoutOrNull(CALL_MS) { outcome { move.surfaces.takeBack(stale) } }
            assertEquals(
                "this handoff is not open: taken back already, or not this task's",
                (refused as? ScreenUnavailableException)?.message,
            )
        }

    @Test(timeout = TEST_MS)
    fun aRepeatedTakeBackOfATicketBeingMovedBackAfterItsTaskClosedLeavesThePlaceUnknown() =
        duringMove(maxDisplays = 1, takingBack = true) { move ->
            assertEquals("closing the task returns", Unit, withTimeoutOrNull(CALL_MS) { move.plan.release() })
            val ticket = checkNotNull(move.ticket)
            val again = withTimeoutOrNull(CALL_MS) { outcome { move.surfaces.takeBack(ticket) } }
            assertTrue("the place is unknown: $again", again is IOException && again !is ScreenUnavailableException)
            assertEquals("the app is already being moved; its place is unknown", (again as IOException).message)

            move.answer.countDown()
            withTimeout(CALL_MS) { outcome { move.finished.await() } }
            assertEquals(1, move.helper.released.count { it == move.plan.held.displayId })
        }

    @Test(timeout = TEST_MS)
    fun aLateTakeBackCannotReleaseTheReplacementHelpersDisplay() =
        duringMove(maxDisplays = 1, takingBack = true) { move ->
            val closing = move.scope.async { move.plan.release() }
            assertEquals("closing the moving task returns", Unit, withTimeoutOrNull(CALL_MS) { closing.await() })

            val oldId = move.plan.held.displayId
            val next = FakeHelperCore(pid = move.helper.pid).apply { nextDisplay = oldId - 1 }
            val probed = CompletableDeferred<Unit>()
            next.onCall = { if (it == "releaseDisplay ${oldId - 1}") probed.complete(Unit) }
            move.source.connect(next)
            val replacement =
                withTimeoutOrNull(CALL_MS) {
                    probed.await()
                    move.surfaces.agentDisplay(task)
                }
            assertEquals(SurfaceAllocation.Ready(move.plan.held.ref), replacement)

            move.answer.countDown()
            val result =
                withTimeout(CALL_MS) {
                    try {
                        move.finished.await()
                        null
                    } catch (moved: IOException) {
                        moved
                    }
                }
            assertTrue(
                "the old call reports that the place is unknown",
                result is IOException && result !is ScreenUnavailableException,
            )
            assertFalse(oldId in move.helper.released)
            assertFalse(oldId in next.released)
            assertEquals(next, move.surfaces.displayOf(task)?.helper)
        }

    @Test(timeout = TEST_MS)
    fun aHelperCanReconnectWhileATakeBackMuteIsWaitingForAnAnswer() =
        duringMove(maxDisplays = 1, takingBack = true, stuck = Stuck.REMUTING) { move ->
            move.source.connect(null)
            val disconnected =
                withTimeoutOrNull(CALL_MS) {
                    move.surfaces.capability.first { it is SurfaceCapability.Unavailable }
                }
            assertNotNull("the disconnect is followed while the mute is still blocked", disconnected)
            assertTrue(move.plan.held.gone)

            move.source.connect(FakeHelperCore(pid = move.helper.pid))
            val reconnected =
                withTimeoutOrNull(CALL_MS) {
                    move.surfaces.capability.first { it is SurfaceCapability.Available }
                }
            assertNotNull("the next helper is probed while the mute is still blocked", reconnected)

            move.answer.countDown()
            withTimeout(CALL_MS) { move.finished.join() }
            assertEquals(emptySet<String>(), move.surfaces.mutedOnLostDisplays.value)
        }

    private fun duringMove(
        maxDisplays: Int,
        takingBack: Boolean,
        withOtherDisplay: Boolean = false,
        stuck: Stuck = Stuck.MOVING,
        check: suspend (BlockedMove) -> Unit,
    ) = runBlocking {
        val io = Executors.newFixedThreadPool(IO_THREADS).asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + io)
        val entered = CountDownLatch(1)
        val answer = CountDownLatch(1)
        try {
            val source = FakeSource()
            val helper = FakeHelperCore()
            val surfaces = HelperSurfaces(source, FakeDevice(), scope, SurfaceConfig(maxDisplays = maxDisplays), io)
            val planner = DisplayPlanner(surfaces, io)
            source.connect(helper)
            assertNotNull(
                withTimeoutOrNull(CALL_MS) { surfaces.capability.first { it is SurfaceCapability.Available } },
            )
            val plan = planner.plan(task) as SurfacePlan.Agent
            if (withOtherDisplay) surfaces.ready(otherTask)
            helper.top[plan.held.displayId] = ANDROID_TASK
            if (stuck == Stuck.REMUTING) surfaces.started(task, "com.mail")
            val ticket = if (takingBack) surfaces.handToUser(task, HandoffKind.LOGIN) else null
            val blocked: (String) -> Boolean =
                when (stuck) {
                    Stuck.MOVING -> { call -> call.startsWith("moveTask $ANDROID_TASK ") }
                    Stuck.ASKING -> { call -> call == "taskOnTop ${plan.held.displayId}" }
                    Stuck.REMUTING -> { call -> call.startsWith("setAudioMuted com.mail true") }
                }
            helper.onCall = { call ->
                if (blocked(call)) {
                    entered.countDown()
                    answer.await(LATCH_S, TimeUnit.SECONDS)
                }
            }
            val finished =
                scope.async {
                    if (ticket == null) {
                        surfaces.handToUser(task, HandoffKind.LOGIN)
                    } else {
                        surfaces.takeBack(ticket)
                    }
                    Unit
                }
            assertTrue("the move entered the helper", entered.await(LATCH_S, TimeUnit.SECONDS))
            check(BlockedMove(MoveSetup(surfaces, planner, helper, source, scope), plan, ticket, answer, finished))
        } finally {
            answer.countDown()
            try {
                withTimeout(CALL_MS) { scope.coroutineContext.job.cancelAndJoin() }
            } finally {
                io.close()
            }
        }
    }

    /** What the move runs on, made before it starts. */
    private class MoveSetup(
        val surfaces: HelperSurfaces,
        val planner: DisplayPlanner,
        val helper: FakeHelperCore,
        val source: FakeSource,
        val scope: CoroutineScope,
    )

    /** The helper call the move is held in: the move itself, the hand-out's question, or the take-back's mute. */
    private enum class Stuck { MOVING, ASKING, REMUTING }

    private class BlockedMove(
        setup: MoveSetup,
        val plan: SurfacePlan.Agent,
        val ticket: HandoffTicket?,
        val answer: CountDownLatch,
        val finished: Deferred<Unit>,
    ) {
        val surfaces = setup.surfaces
        val planner = setup.planner
        val helper = setup.helper
        val source = setup.source
        val scope = setup.scope
    }

    private companion object {
        val task = TaskId("moving")
        val otherTask = TaskId("other")
        const val ANDROID_TASK = 77
        const val IO_THREADS = 4
        const val CALL_MS = 2_000L
        const val LATCH_S = 15L
        const val TEST_MS = 60_000L
        val LIMIT_REACHED =
            SurfaceAllocation.Unavailable(
                SurfaceUnavailableReason.CREATE_FAILED,
                "the limit of 1 agent display(s) at once is reached",
            )
    }
}
