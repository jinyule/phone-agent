@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.helper.FakeHelperCore
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A helper that comes while a mute is in flight on a display of the one before (WP14 D PR1 r2 M6,
 * wp04 N2): following it does not wait for the old helper's answer. What the displays lost with a
 * helper that went leave muted is in [HelperSurfacesTest].
 */
@RunWith(AndroidJUnit4::class)
class FollowMuteInFlightTest {
    @Test(timeout = 60_000)
    fun aNewHelperIsFollowedWithoutWaitingForTheOldOneToAnswerAMuteInFlight() =
        runTest {
            val helper = FakeHelperCore(pid = 100)
            val source = FakeSource()
            val surfaces = helperSurfaces(source, FakeDevice(), SurfaceConfig(), StandardTestDispatcher(testScheduler))
            source.connect(helper)
            runCurrent()
            surfaces.ready(TaskId("t1"))
            val held = checkNotNull(surfaces.displayOf(TaskId("t1")))
            val asked = CountDownLatch(1)
            val answer = CountDownLatch(1)
            val answered = AtomicBoolean(false)
            helper.onCall = {
                if (it == "setAudioMuted com.x true") {
                    asked.countDown()
                    // Bounded: a follow that waits for this answer gets it once the bound is up.
                    answer.await(BOUND_S, TimeUnit.SECONDS)
                    answered.set(true)
                }
            }
            // A spill moved back by the spill watch is muted off the surfaces' mutex (SpillWatch.moved).
            val spill = thread(name = "spill") { held.muteMoved(9, listOf("com.x")) }
            assertTrue(asked.await(BOUND_S, TimeUnit.SECONDS))

            // Another helper comes while the old one has not answered (HelperClient tells listeners first).
            source.connect(FakeHelperCore(pid = 200))
            runCurrent()
            val followed =
                "gone ${held.gone}, answered ${answered.get()}, reported ${surfaces.mutedOnLostDisplays.value}"
            answer.countDown()
            spill.join(TimeUnit.SECONDS.toMillis(BOUND_S))

            assertEquals(
                "gone true, answered false, reported []; spill done true",
                "$followed; spill done ${!spill.isAlive}",
            )
        }

    private companion object {
        const val BOUND_S = 5L
    }
}
