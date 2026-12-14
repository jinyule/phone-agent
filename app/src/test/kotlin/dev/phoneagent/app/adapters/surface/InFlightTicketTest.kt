@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenUnavailableException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import kotlin.coroutines.CoroutineContext

/**
 * A ticket taken back again while its take-back is in flight, in virtual time, once the display
 * and Android task ids it names were given out again: to the same task or to another one.
 */
@RunWith(AndroidJUnit4::class)
class InFlightTicketTest {
    private val moving = TaskId("moving")
    private val other = TaskId("other")
    private val source = FakeSource()

    @Test
    fun theTicketInFlightLeavesThePlaceUnknownOnceItsTaskHasAnotherDisplay() =
        runTest {
            val io = StandardTestDispatcher(testScheduler)
            val caller = Pausing(StandardTestDispatcher(testScheduler))
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            val first = FakeHelperCore(pid = 100)
            source.connect(first)
            runCurrent()
            val oldId = surfaces.ready(moving).displayId
            val old = checkNotNull(surfaces.displayOf(moving))
            first.top[oldId] = ANDROID_TASK
            val ticket = surfaces.handToUser(moving, HandoffKind.LOGIN)
            // The helper has moved the app back; the take-back has not settled yet.
            first.onCall = { call -> if (call == "moveTask $ANDROID_TASK $oldId") caller.pauseNext = true }
            val taking = async(caller) { outcome { surfaces.takeBack(ticket) } }
            val again: String
            try {
                runCurrent()
                // The task is closed and its helper replaced; the task gets a display of the same id.
                surfaces.release(moving)
                val second = FakeHelperCore(pid = 101)
                source.connect(second)
                runCurrent()
                val newId = surfaces.ready(moving).displayId
                again =
                    "paused ${caller.isPaused}, old gone ${old.gone}, same id ${newId == oldId}, " +
                    "new helper ${surfaces.displayOf(moving)?.helper === second}, " +
                    "again ${kindOf(outcome { surfaces.takeBack(ticket) })}"
            } finally {
                caller.resume()
            }

            assertEquals(
                "paused true, old gone true, same id true, new helper true, again place unknown; first place unknown",
                "$again; first ${kindOf(taking.await())}",
            )
        }

    @Test
    fun anotherTasksOldTicketNamingTheDisplayInFlightIsNotOpen() =
        runTest {
            val io = Pausing(StandardTestDispatcher(testScheduler))
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), io)
            val first = FakeHelperCore(pid = 100)
            source.connect(first)
            runCurrent()
            val oldId = surfaces.ready(other).displayId
            first.top[oldId] = ANDROID_TASK
            val expired = surfaces.handToUser(other, HandoffKind.LOGIN)
            // Another helper: the other task's display went with the first; the ids are given out again.
            val second = FakeHelperCore(pid = 101)
            source.connect(second)
            runCurrent()
            val newId = surfaces.ready(moving).displayId
            second.top[newId] = ANDROID_TASK
            val current = surfaces.handToUser(moving, HandoffKind.LOGIN)
            io.pauseNext = true
            val taking = async { surfaces.takeBack(current) }
            val tickets: String
            try {
                runCurrent()
                tickets =
                    "same place ${expired.from == current.from && expired.token == current.token}, " +
                    "paused ${io.isPaused}, " +
                    "old ticket ${kindOf(outcome { surfaces.takeBack(expired) })}, " +
                    "in flight ${kindOf(outcome { surfaces.takeBack(current) })}"
            } finally {
                io.resume()
            }

            assertEquals(
                "same place true, paused true, old ticket unavailable, in flight place unknown; back true",
                "$tickets; back ${taking.await() == current.from}",
            )
        }

    /** A take-back's outcome: back where it was, refused before anything moved, or the place unknown. */
    private fun kindOf(result: Any?): String =
        when (result) {
            is ScreenUnavailableException -> "unavailable"
            is IOException -> "place unknown"
            else -> "$result"
        }

    /** Holds the next block dispatched once [pauseNext] is set, until [resume]. */
    private class Pausing(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        var pauseNext = false
        private var held: (() -> Unit)? = null
        val isPaused: Boolean get() = held != null

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (pauseNext) {
                pauseNext = false
                check(held == null) { "one block is held at a time" }
                held = { delegate.dispatch(context, block) }
            } else {
                delegate.dispatch(context, block)
            }
        }

        fun resume() {
            val resumed = held
            held = null
            resumed?.invoke()
        }
    }

    private companion object {
        const val ANDROID_TASK = 77
    }
}
