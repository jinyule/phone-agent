@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * A take-back that moves nothing and leaves the app with the user (WP14 D PR1 r2 M7b): cancelled
 * while its move waits for io, or refused by the helper while the app is still on top of the main
 * display, its caller cancelled meanwhile or not (r3 T2). As for a dropped hand-out
 * ([HandOutDroppedTest]), the packages the hand-out took along are forgotten, and a later take-back
 * does not mute them on the main display. One after which it is unknown where the app is keeps
 * them, and the later take-back mutes them again.
 */
@RunWith(AndroidJUnit4::class)
class TakeBackKeptByUserTest {
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")
    private val windows = FakeHost()

    /**
     * com.mail's task 77 (with a moved-back com.inbox, com.video under it on the agent display)
     * handed over, then taken back by [takeBack], which says how it ended; then com.news handed
     * over and taken back. That, the task's mutes after the first take-back, and what the helper
     * muted in the end.
     */
    private suspend fun TestScope.keptAfter(
        takeBack: suspend (HelperSurfaces, HandoffTicket, Hooked) -> String,
    ): String {
        val source = FakeSource()
        val io = Hooked(StandardTestDispatcher(testScheduler))
        val surfaces = helperSurfaces(source, FakeDevice().apply { host = windows }, SurfaceConfig(), io)
        source.connect(helper)
        runCurrent()
        val display = surfaces.ready(task).displayId
        val held = checkNotNull(surfaces.displayOf(task))
        surfaces.started(task, "com.video")
        surfaces.started(task, "com.mail")
        held.muteMoved(77, listOf("com.inbox"))
        helper.top[display] = 77
        helper.packagesOf[77] = listOf("com.mail")
        helper.othersOn[display] = setOf("com.video")
        val ended = takeBack(surfaces, surfaces.handToUser(task, HandoffKind.LOGIN), io)
        val kept = "$ended, on main ${helper.top[0]}, handed ${held.handed}, muted for the task ${held.mutes()}"

        surfaces.started(task, "com.news")
        helper.top[display] = 78
        helper.packagesOf[78] = listOf("com.news")
        surfaces.takeBack(surfaces.handToUser(task, HandoffKind.OTHER))
        return "$kept; after com.news's handoff: helper ${helper.muted}"
    }

    @Test
    fun aTakeBackCancelledWhileItsMoveWaitsForIoForgetsTheAppsPackages() =
        runTest {
            val got =
                keptAfter { surfaces, ticket, io ->
                    val caller = launch { surfaces.takeBack(ticket) }
                    io.beforeTheNextBlock = { caller.cancel() }
                    caller.join()
                    "cancelled ${caller.isCancelled}"
                }

            assertEquals("cancelled true, $KEPT", got)
        }

    @Test
    fun aTakeBackTheHelperRefusedWhileTheAppIsOnTheMainDisplayForgetsTheAppsPackages() =
        runTest {
            val got =
                keptAfter { surfaces, ticket, _ ->
                    val moves = helper.move
                    helper.move = { taskId, displayId -> taskId != 77 && moves(taskId, displayId) }
                    val ended =
                        try {
                            surfaces.takeBack(ticket)
                            "taken back"
                        } catch (refused: ScreenUnavailableException) {
                            refused.message.orEmpty()
                        }
                    helper.move = moves
                    ended
                }

            assertEquals("the helper did not move the app back to the agent display, $KEPT", got)
        }

    @Test
    fun aPackageATaskThatCameOnTheDisplayWhileTheUserHadTheAppUsesStaysMuted() =
        runTest {
            // While the user has com.mail's 77, a task of com.video with a page of com.mail comes
            // to the top of the agent display; then the helper refuses the move back.
            val got =
                keptAfter { surfaces, ticket, _ ->
                    helper.top[ticket.from.displayId] = 76
                    helper.packagesOf[76] = listOf("com.video", "com.mail")
                    val moves = helper.move
                    helper.move = { taskId, displayId -> taskId != 77 && moves(taskId, displayId) }
                    val ended =
                        try {
                            surfaces.takeBack(ticket)
                            "taken back"
                        } catch (refused: ScreenUnavailableException) {
                            refused.message.orEmpty()
                        }
                    helper.move = moves
                    ended
                }

            assertEquals(
                "the helper did not move the app back to the agent display, on main 77, handed null, " +
                    "muted for the task [com.video, com.mail]; after com.news's handoff: " +
                    "helper {com.video=true, com.mail=true, com.inbox=false, com.news=true}",
                got,
            )
        }

    @Test
    fun aTakeBackRefusedWhileTheHelperCannotTellTheDisplaysTasksForgetsNothing() =
        runTest {
            // Neither com.mail, which the app took along, nor com.inbox, muted when its task was
            // moved back, is forgotten.
            val got =
                keptAfter { surfaces, ticket, _ ->
                    val display = ticket.from.displayId
                    helper.unknownTop += display
                    val moves = helper.move
                    helper.move = { taskId, displayId -> taskId != 77 && moves(taskId, displayId) }
                    val ended =
                        try {
                            surfaces.takeBack(ticket)
                            "taken back"
                        } catch (refused: ScreenUnavailableException) {
                            refused.message.orEmpty()
                        }
                    helper.move = moves
                    helper.unknownTop -= display
                    ended
                }

            assertEquals("the helper did not move the app back to the agent display, on main 77, $KEPT_ALL", got)
        }

    @Test
    fun aTakeBackTheHelperRefusedAsItsCallerWasCancelledForgetsTheAppsPackages() =
        runTest {
            // WP14 D PR1 r3 T2 (Codex B2): the refusal comes back on io after the caller, off io,
            // was cancelled, so the block's result is dropped as it ends.
            val got =
                keptAfter { surfaces, ticket, _ ->
                    val moves = helper.move
                    lateinit var caller: Job
                    helper.move = { taskId, displayId ->
                        if (taskId == 77) {
                            caller.cancel()
                            false
                        } else {
                            moves(taskId, displayId)
                        }
                    }
                    caller = launch { surfaces.takeBack(ticket) }
                    caller.join()
                    helper.move = moves
                    "cancelled ${caller.isCancelled}"
                }

            assertEquals("cancelled true, $KEPT", got)
        }

    @Test
    fun aTakeBackRefusedAfterWhichTheAppLeftTheMainDisplaysTopKeepsItsPackages() =
        runTest {
            // WP14 D PR1 r3 T2 (wp04 U1): where the app is is unknown.
            val got =
                keptAfter { surfaces, ticket, _ ->
                    val moves = helper.move
                    helper.move = { taskId, displayId ->
                        if (taskId == 77) {
                            helper.top.remove(0)
                            false
                        } else {
                            moves(taskId, displayId)
                        }
                    }
                    val ended = endOf { surfaces.takeBack(ticket) }
                    helper.move = moves
                    ended
                }

            assertEquals("IOException, on main null, $KEPT_ALL", got)
        }

    @Test
    fun aTakeBackWhoseMoveTheHelperDoesNotAnswerKeepsItsPackages() =
        runTest {
            // WP14 D PR1 r3 T2 (wp04 U2): the helper may have moved the app back.
            val got =
                keptAfter { surfaces, ticket, _ ->
                    helper.onCall = { call ->
                        if (call.startsWith("moveTask 77 ") && call != "moveTask 77 0") {
                            helper.onCall = {}
                            throw HelperCallException("$call: the helper is gone", IllegalStateException("gone"))
                        }
                    }
                    endOf { surfaces.takeBack(ticket) }
                }

            assertEquals("HelperCallException, on main 77, $KEPT_ALL", got)
        }

    /**
     * The take-back of [ticket] by a caller on [context], cancelled as the helper refuses the move
     * of 77, as the caller sees it end: returned, its cancellation, or the [IOException] it got.
     */
    private suspend fun TestScope.refusedWhileCancelled(
        surfaces: HelperSurfaces,
        ticket: HandoffTicket,
        context: CoroutineContext,
    ): String {
        val moves = helper.move
        lateinit var caller: Job
        var ended = "not ended"
        helper.move = { taskId, displayId ->
            if (taskId == 77) {
                caller.cancel()
                false
            } else {
                moves(taskId, displayId)
            }
        }
        caller =
            launch(context) {
                ended =
                    try {
                        surfaces.takeBack(ticket)
                        "returned"
                    } catch (failed: IOException) {
                        failed.javaClass.simpleName
                    }
            }
        // Nothing else ended it: the cancellation reached the caller.
        caller.invokeOnCompletion { cause ->
            if (ended == "not ended" && cause is CancellationException) ended = "CancellationException"
        }
        caller.join()
        helper.move = moves
        return "$ended, cancelled ${caller.isCancelled}"
    }

    @Test
    fun aRefusedTakeBackWhoseCallerOnIoWasCancelledEndsInItsCancellation() =
        runTest {
            // On io, the block's end does not check the caller.
            val got = keptAfter { surfaces, ticket, io -> refusedWhileCancelled(surfaces, ticket, io) }

            assertEquals("CancellationException, cancelled true, $KEPT", got)
        }

    @Test
    fun aRefusedTakeBackWhoseLookAtTheMainDisplayIsNotAnsweredEndsInTheCallersCancellation() =
        runTest {
            // Off io; the look that judges the refusal is not answered, so where the app is is
            // unknown.
            val got =
                keptAfter { surfaces, ticket, _ ->
                    helper.onCall = unansweredOnce("topTask 0")
                    refusedWhileCancelled(surfaces, ticket, EmptyCoroutineContext)
                }

            assertEquals("CancellationException, cancelled true, on main 77, $KEPT_ALL", got)
        }

    @Test
    fun aRefusedTakeBackWhoseLookAtTheMainDisplayIsNotAnsweredKeepsItsPackages() =
        runTest {
            val got =
                keptAfter { surfaces, ticket, _ ->
                    val moves = helper.move
                    helper.move = { taskId, displayId -> taskId != 77 && moves(taskId, displayId) }
                    helper.onCall = unansweredOnce("topTask 0")
                    val ended = endOf { surfaces.takeBack(ticket) }
                    helper.move = moves
                    ended
                }

            assertEquals("HelperCallException, on main 77, $KEPT_ALL", got)
        }

    /** A hook that makes the helper's next [call] go unanswered, once. */
    private fun unansweredOnce(call: String): (String) -> Unit =
        { made ->
            if (made == call) {
                helper.onCall = {}
                throw HelperCallException("$made: the helper is gone", IllegalStateException("gone"))
            }
        }

    /** How [takeBack] ended: the class of the [IOException] it threw. */
    private suspend fun endOf(takeBack: suspend () -> Unit): String =
        try {
            takeBack()
            "taken back"
        } catch (unknown: IOException) {
            unknown.javaClass.simpleName
        }

    private companion object {
        const val KEPT =
            "on main 77, handed null, muted for the task [com.video]; after com.news's handoff: " +
                "helper {com.video=true, com.mail=false, com.inbox=false, com.news=true}"

        /** What an app whose place is unknown leaves: its packages, muted again by the later take-back. */
        const val KEPT_ALL =
            "handed null, muted for the task [com.video, com.mail, com.inbox]; after com.news's handoff: " +
                "helper {com.video=true, com.mail=true, com.inbox=true, com.news=true}"
    }
}
