@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCallException
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.HandoffTicket
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * How a take-back of [HelperSurfaces] fails (design C5, C8; WP14 r1 B-B1): a
 * ScreenUnavailableException only when the app stays on the main display, a plain IOException when
 * where it is is unknown; once the helper moved it back, its packages are muted again however the
 * wait for it ends. The ticket is spent either way.
 */
@RunWith(AndroidJUnit4::class)
class TakeBackTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val helper = FakeHelperCore(pid = 100)
    private val task = TaskId("t1")

    private fun TestScope.surfaces(io: CoroutineDispatcher = StandardTestDispatcher(testScheduler)): HelperSurfaces =
        helperSurfaces(source, device, SurfaceConfig(), io).also {
            source.connect(helper)
            runCurrent()
        }

    /** [task]'s display, with com.mail started on it and task 77 handed to the user. */
    private suspend fun handedOver(surfaces: HelperSurfaces): Pair<SurfaceRef, HandoffTicket> {
        val display = surfaces.ready(task)
        surfaces.started(task, "com.mail")
        helper.top[display.displayId] = 77
        return display to surfaces.handToUser(task, HandoffKind.LOGIN)
    }

    /** How [block] ended: `SUE: <message>`, `IO: <class>`, or `returned`. */
    private suspend fun ended(block: suspend () -> Unit): String =
        try {
            block()
            "returned"
        } catch (stayed: ScreenUnavailableException) {
            "SUE: ${stayed.message}"
        } catch (unknown: IOException) {
            "IO: ${unknown.javaClass.simpleName}"
        }

    /** A failure of the helper call [name], thrown once from [FakeHelperCore.onCall]. */
    private fun unansweredOnce(name: String): (String) -> Unit {
        var thrown = false
        return { call ->
            if (call == name && !thrown) {
                thrown = true
                throw HelperCallException("$call: the helper is gone", IllegalStateException("gone"))
            }
        }
    }

    /** One way a take-back fails: what [breakIt] does to the helper, how it ends, whether it mutes again. */
    private class Case(
        val name: String,
        val breakIt: FakeHelperCore.() -> Unit,
        val ended: String,
        val mutedAgain: Boolean,
    )

    private val cases =
        listOf(
            Case(
                "refused, the app still on top of the main display",
                { move = { _, _ -> false } },
                "SUE: the helper did not move the app back to the agent display",
                mutedAgain = false,
            ),
            Case(
                "refused, the app no longer on top of the main display",
                {
                    move = { _, _ ->
                        top.remove(0)
                        false
                    }
                },
                "IO: IOException",
                mutedAgain = false,
            ),
            Case(
                "the move not answered",
                { onCall = unansweredOnce("moveTask 77 12") },
                "IO: HelperCallException",
                mutedAgain = false,
            ),
            Case(
                "moved, but not on top of the agent display in time",
                {
                    // Another task of the app (88) is on top of the agent display.
                    move = { taskId, displayId ->
                        top.entries.removeIf { it.value == taskId }
                        top[displayId] = 88
                        true
                    }
                },
                "IO: IOException",
                mutedAgain = true,
            ),
            Case(
                "moved, the wait for it on top not answered",
                { onCall = unansweredOnce("topTask 12") },
                "IO: HelperCallException",
                mutedAgain = true,
            ),
        )

    @Test
    fun aTakeBackIsUnavailableOnlyWhileTheAppStaysOnTheMainDisplayAndMutesAgainOnceMoved() =
        runTest {
            val surfaces = surfaces()
            val wrong = ArrayList<String>()
            for (case in cases) {
                helper.move = { taskId, displayId -> moved(taskId, displayId) }
                helper.onCall = {}
                helper.top.clear()
                val (_, ticket) = handedOver(surfaces)
                helper.apply(case.breakIt)
                val got = ended { surfaces.takeBack(ticket) }
                val muted = helper.muted["com.mail"]
                helper.move = { taskId, displayId -> moved(taskId, displayId) }
                helper.onCall = {}
                val again = ended { surfaces.takeBack(ticket) }
                if (got != case.ended) wrong += "${case.name}: $got"
                if (muted != case.mutedAgain) wrong += "${case.name}: muted $muted"
                if (again != "SUE: $NOT_OPEN") wrong += "${case.name} not spent: $again"
            }

            assertEquals(emptyList<String>(), wrong)
        }

    @Test
    fun anAppShownOnTheMainDisplayWhileItIsMovedBackIsMutedAgainWithTheRest() =
        runTest {
            val surfaces = surfaces()
            val (_, ticket) = handedOver(surfaces)
            // Its window shows on the main display while the helper moves it back: still the
            // handoff's, not opened there by the user (WP14 r2 N-3).
            helper.onCall = { if (it == "moveTask 77 12") surfaces.shownOnMain("com.mail") }

            surfaces.takeBack(ticket)

            assertEquals(mapOf("com.mail" to true), helper.muted)
            assertEquals(listOf("com.mail"), surfaces.displayOf(task)?.mutes())
        }

    /** The fake's own move: [taskId] leaves every display and goes on top of [displayId]. */
    private fun moved(
        taskId: Int,
        displayId: Int,
    ): Boolean {
        helper.top.entries.removeIf { it.value == taskId }
        helper.top[displayId] = taskId
        return true
    }

    @Test
    fun aTakeBackMovedBackButNotOnTopInTimeIsNotUnavailableAndMutesAgain() =
        runTest {
            val surfaces = surfaces()
            val (display, ticket) = handedOver(surfaces)
            // The helper moves task 77 back and answers true; another task of the app (88, a dialog
            // in its own task) is on top of the agent display (review probe P1).
            helper.move = { taskId, displayId ->
                helper.top.entries.removeIf { it.value == taskId }
                helper.top[displayId] = 88
                true
            }

            val got = ended { surfaces.takeBack(ticket) }

            assertEquals("IO: IOException", got)
            assertNull("the app is not on the main display", helper.top[0])
            assertEquals(88, helper.top[display.displayId])
            assertEquals(mapOf("com.mail" to true), helper.muted)
        }

    @Test
    fun aTakeBackCancelledWhileWaitingForTheAppEndsWithTheCancellationAndMutesAgain() =
        runTest {
            val io = StandardTestDispatcher(testScheduler)
            val surfaces = surfaces(io)
            val (_, ticket) = handedOver(surfaces)
            // Moved back, never on top: the take-back waits until it is cancelled.
            helper.move = { _, displayId -> true.also { helper.top[displayId] = 88 } }
            var failed: IOException? = null
            val caller =
                launch {
                    try {
                        surfaces.takeBack(ticket)
                    } catch (unknown: IOException) {
                        failed = unknown
                    }
                }
            advanceTimeBy(500)
            caller.cancel()
            caller.join()

            assertTrue(caller.isCancelled)
            assertNull("ended by the cancellation, not as unavailable: $failed", failed)
            assertEquals(mapOf("com.mail" to true), helper.muted)
            assertEquals("SUE: $NOT_OPEN", ended { surfaces.takeBack(ticket) })
        }

    /**
     * A take-back called by a caller cancelled before the call (a stop after the user's answer),
     * on [io] or not: the helper calls it made, and whether its ticket still takes the app back.
     */
    private suspend fun TestScope.takeBackOnACancelledCaller(callerOnIo: Boolean): String {
        val io = StandardTestDispatcher(testScheduler)
        val surfaces = surfaces(io)
        val (display, ticket) = handedOver(surfaces)
        val before = helper.calls.size
        val caller =
            launch(if (callerOnIo) io else EmptyCoroutineContext) {
                coroutineContext.job.cancel()
                surfaces.takeBack(ticket)
            }
        caller.join()
        val calls = helper.calls.drop(before)
        val back = surfaces.takeBack(ticket)
        val same = if (back == display) "its own display" else "display ${back.displayId}, not ${display.displayId}"
        return "cancelled ${caller.isCancelled}, calls $calls, then back on $same"
    }

    @Test
    fun aCancelledCallerMovesNothingAndKeepsItsTicket() =
        runTest {
            val other = takeBackOnACancelledCaller(callerOnIo = false)
            val onIo = takeBackOnACancelledCaller(callerOnIo = true)

            assertEquals("cancelled true, calls [], then back on its own display", other)
            assertEquals("cancelled true, calls [], then back on its own display", onIo)
        }

    /**
     * A take-back whose caller, on [io] or not, is cancelled while the helper moves the app back
     * (WP14 r2 S1): what is on top of the agent display then, and whether the app is muted again.
     */
    private suspend fun TestScope.cancelledWhileTheHelperMovesIt(callerOnIo: Boolean): String {
        val io = StandardTestDispatcher(testScheduler)
        val surfaces = surfaces(io)
        val (display, ticket) = handedOver(surfaces)
        lateinit var caller: Job
        helper.onCall = { call -> if (call == "moveTask 77 ${display.displayId}") caller.cancel() }
        caller = launch(if (callerOnIo) io else EmptyCoroutineContext) { surfaces.takeBack(ticket) }
        caller.join()
        helper.onCall = {}
        return "cancelled ${caller.isCancelled}, on top ${helper.top[display.displayId]}, muted ${helper.muted}"
    }

    @Test
    fun aCallerCancelledWhileTheHelperMovesTheAppBackMutesItAgain() =
        runTest {
            val offIo = cancelledWhileTheHelperMovesIt(callerOnIo = false)
            val onIo = cancelledWhileTheHelperMovesIt(callerOnIo = true)

            val back = "cancelled true, on top 77, muted {com.mail=true}"
            assertEquals(listOf("off io: $back", "on io: $back"), listOf("off io: $offIo", "on io: $onIo"))
        }

    /**
     * A take-back during which another helper connects ([FakeSource.connect], as HelperClient tells
     * its listeners before it retires the old helper) at the take-back's first call [at] (of the
     * agent display's id) to the old helper; with [destroyed], the old helper's display, and the app
     * on it, are gone at once (DESTROY_CONTENT_ON_REMOVAL). How the take-back ended, and the old
     * helper's calls after that one.
     */
    private suspend fun TestScope.takeBackWhileTheHelperChanges(
        at: (Int) -> String,
        destroyed: Boolean,
    ): Pair<String, List<String>> {
        val source = FakeSource()
        val old = FakeHelperCore(pid = 100)
        val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
        source.connect(old)
        runCurrent()
        val display = surfaces.ready(task)
        surfaces.started(task, "com.mail")
        old.top[display.displayId] = 77
        val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
        var changedAt = -1
        old.onCall = { call ->
            if (changedAt < 0 && call == at(display.displayId)) {
                changedAt = old.calls.size
                source.connect(FakeHelperCore(pid = 101))
                if (destroyed) {
                    old.displays.clear()
                    old.top.remove(display.displayId)
                }
            }
        }
        val how = ended { surfaces.takeBack(ticket) }
        assertTrue("the helper changed at ${at(display.displayId)}", changedAt >= 0)
        return how to old.calls.drop(changedAt)
    }

    @Test
    fun aTakeBackDuringWhichTheHelperChangesIsNotUnavailableAndDoesNotReturn() =
        runTest {
            // The display goes with the old helper: a return would say the app is on it, an SUE
            // that it stays with the user. Neither is known (WP14 r2 B).
            val atTheRemute = takeBackWhileTheHelperChanges({ "setAudioMuted com.mail true" }, destroyed = true)
            val onceOnTop = takeBackWhileTheHelperChanges({ "topTask $it" }, destroyed = false)

            assertEquals(
                listOf("at the re-mute: IO: IOException", "once on top: IO: IOException"),
                listOf("at the re-mute: ${atTheRemute.first}", "once on top: ${onceOnTop.first}"),
            )
        }

    @Test
    fun aHelperThatChangedIsNotAskedToMuteAgain() =
        runTest {
            // Retired, it restores its mutes and exits; one it sets after the restore stays (WP14 r2 B-a).
            val duringTheMove = takeBackWhileTheHelperChanges({ "moveTask 77 $it" }, destroyed = false)
            val onceOnTop = takeBackWhileTheHelperChanges({ "topTask $it" }, destroyed = false)

            assertEquals(
                listOf(
                    "during the move: IO: IOException, then setAudioMuted calls []",
                    "once on top: IO: IOException, then setAudioMuted calls []",
                ),
                listOf("during the move" to duringTheMove, "once on top" to onceOnTop).map { (at, how) ->
                    val mutes = how.second.filter { it.startsWith("setAudioMuted") }
                    "$at: ${how.first}, then setAudioMuted calls $mutes"
                },
            )
        }

    private companion object {
        const val NOT_OPEN = "this handoff is not open: taken back already, or not this task's"
    }
}
