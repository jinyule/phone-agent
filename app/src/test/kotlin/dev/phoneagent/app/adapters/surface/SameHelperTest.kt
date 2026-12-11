@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.app.helper.HelperCore
import dev.phoneagent.app.helper.MuteAnswer
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.ports.ScreenUnavailableException
import dev.phoneagent.core.ports.SurfaceAllocation
import dev.phoneagent.core.ports.SurfaceCapability
import dev.phoneagent.core.ports.SurfaceKind
import dev.phoneagent.core.ports.SurfaceRef
import dev.phoneagent.core.ports.SurfaceUnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * A helper replaced by a new one that got its pid is another helper all the same
 * ([dev.phoneagent.app.helper.isSameHelper]): its displays, probe, handoffs and release leftovers
 * are not the new one's.
 */
@RunWith(AndroidJUnit4::class)
class SameHelperTest {
    private val source = FakeSource()
    private val device = FakeDevice()
    private val old = FakeHelperCore(pid = 100)

    /** The helper that replaces [old], with its pid. */
    private val samePid = FakeHelperCore(pid = 100).apply { nextDisplay = 40 }
    private val task = TaskId("t1")

    private fun TestScope.surfaces(): HelperSurfaces =
        helperSurfaces(source, device, SurfaceConfig(), StandardTestDispatcher(testScheduler))

    /** Connects [next] and follows it. */
    private fun TestScope.connected(next: HelperCore?) {
        source.connect(next)
        runCurrent()
    }

    @Test
    fun aHelperReplacedByOneWithItsPidTakesItsDisplaysAway() =
        runTest {
            val surfaces = surfaces()
            val lost = ArrayList<TaskId>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { surfaces.lost.collect { lost += it } }
            connected(old)
            surfaces.ready(task)

            connected(samePid)

            assertEquals(listOf(task), lost)
            assertNull("the old helper's display is gone", surfaces.displayOf(task))
            assertTrue("the old frames closed", device.queues[1].closed)
            assertEquals("the old helper is not asked to release", listOf(11), old.released)
        }

    @Test
    fun aHelperWithThePidOfTheOneProbedIsProbedItselfBeforeItMakesADisplay() =
        runTest {
            val surfaces = surfaces()
            connected(old)

            connected(samePid)
            val made = surfaces.agentDisplay(task)

            assertEquals(1, samePid.calls.count { it == "probe" })
            assertEquals(SurfaceAllocation.Ready(SurfaceRef(41, SurfaceKind.AGENT)), made)
            assertEquals(SurfaceCapability.Available(concurrentTasks = false), surfaces.capability.value)
        }

    @Test
    fun aHelperReplacedByOneWithItsPidWhileTheDisplayIsMadeGivesNoDisplay() =
        runTest {
            val surfaces = surfaces()
            connected(old)
            var switched = false
            device.exists = { displayId ->
                if (displayId == 12 && !switched) {
                    switched = true
                    source.connect(samePid)
                }
                switched
            }

            val allocation = surfaces.agentDisplay(task)
            val madeFrames = device.queues.last()
            runCurrent()

            val notReady = SurfaceAllocation.Unavailable(SurfaceUnavailableReason.PRIVILEGE_NOT_READY, NOT_READY)
            assertEquals(notReady, allocation)
            assertTrue("the frames of the display made closed", madeFrames.closed)
            assertEquals("the old helper is not asked to release", listOf(11), old.released)
        }

    @Test
    fun aHandoffWhileAHelperWithThePidIsConnectedAndNotFollowedYetIsUnavailable() =
        runTest {
            val surfaces = surfaces()
            connected(old)
            val display = surfaces.ready(task)
            old.top[display.displayId] = 77
            source.helper = samePid

            val message =
                try {
                    surfaces.handToUser(task, HandoffKind.LOGIN)
                    null
                } catch (unavailable: ScreenUnavailableException) {
                    unavailable.message
                }

            assertEquals("the helper that made the agent display is gone", message)
            assertEquals(emptyList<String>(), old.calls.filter { it.startsWith("moveTask") })
        }

    @Test
    fun aReleaseWhileAHelperWithThePidIsConnectedAndNotFollowedYetAsksTheOldOneNothing() =
        runTest {
            val surfaces = surfaces()
            connected(old)
            surfaces.ready(task)
            surfaces.started(task, MAIL)
            source.helper = samePid
            val before = old.calls.size

            surfaces.release(task)
            val atRelease = surfaces.mutedAfterRelease.value
            connected(samePid)

            assertEquals(emptyList<String>(), old.calls.drop(before))
            assertEquals("nothing left: the new helper restores it", emptySet<String>(), atRelease)
            assertEquals(emptySet<String>(), surfaces.mutedAfterRelease.value)
        }

    @Test
    fun whatAReleaseLeftGoesOnceAHelperWithThePidComes() =
        runTest {
            val surfaces = surfaces()
            connected(old)
            surfaces.ready(task)
            surfaces.started(task, MAIL)
            old.muteAnswer = { _, muted -> if (muted) MuteAnswer.DONE else MuteAnswer.UNCERTAIN }
            surfaces.release(task)
            val seen = mutableListOf("released ${surfaces.mutedAfterRelease.value}")

            connected(old)
            seen += "the same helper followed again ${surfaces.mutedAfterRelease.value}"
            connected(samePid)
            seen += "a helper with its pid ${surfaces.mutedAfterRelease.value}"

            assertEquals(
                listOf(
                    "released [$MAIL]",
                    "the same helper followed again [$MAIL]",
                    "a helper with its pid []",
                ),
                seen,
            )
        }

    @Test
    fun aTakeBackDuringWhichAHelperWithThePidConnectsDoesNotReturnOrMuteAgain() =
        runTest {
            val surfaces = surfaces()
            connected(old)
            val display = surfaces.ready(task)
            surfaces.started(task, MAIL)
            old.top[display.displayId] = 77
            val ticket = surfaces.handToUser(task, HandoffKind.LOGIN)
            var changedAt = -1
            old.onCall = { call ->
                if (changedAt < 0 && call == "topTask ${display.displayId}") {
                    changedAt = old.calls.size
                    source.connect(samePid)
                }
            }

            val how =
                try {
                    surfaces.takeBack(ticket)
                    "returned"
                } catch (unknown: IOException) {
                    "IO: ${unknown.javaClass.simpleName}"
                }

            assertTrue("the helper changed at the take-back's top check", changedAt >= 0)
            assertEquals("IO: IOException", how)
            val mutesAfter = old.calls.drop(changedAt).filter { it.startsWith("setAudioMuted") }
            assertEquals("the old helper is not asked to mute again", emptyList<String>(), mutesAfter)
        }

    private companion object {
        const val MAIL = "com.mail"
        const val NOT_READY =
            "the privileged helper or the accessibility service changed or is not connected; they are probed again first"
    }
}
