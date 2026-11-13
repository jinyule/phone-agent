@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.FakeHost
import dev.phoneagent.app.adapters.screen.ProbeOverlay
import dev.phoneagent.app.helper.FakeHelperCore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** [SurfaceProber]'s probe window when the probe is cancelled as the window shows (WP14 r2 S2). */
@RunWith(AndroidJUnit4::class)
class SurfaceProberTest {
    /**
     * A probe whose first [refusals] window requests are refused, and whose next one shows the
     * window while the probe is cancelled: how often that window was closed, and what is left.
     */
    private suspend fun TestScope.cancelledAsTheWindowShows(refusals: Int): String {
        val device = FakeDevice().apply { time = testScheduler.timeSource }
        val helper = FakeHelperCore(pid = 100)
        val host = FakeHost()
        val show = host.showWindow
        var requests = 0
        var closed = 0
        lateinit var probe: Job
        host.showWindow = { displayId ->
            requests++
            if (requests <= refusals) {
                ProbeOverlay.Refused("BadTokenException: token null")
            } else {
                probe.cancel()
                val window = show(displayId) as ProbeOverlay.Shown
                ProbeOverlay.Shown {
                    closed++
                    window.close()
                }
            }
        }
        probe = launch { SurfaceProber(device, SurfaceConfig()).probe(helper, host) }
        probe.join()
        return "requests $requests, closed $closed, windows left ${host.windowsOn(11).size}, " +
            "probe display released ${helper.released}, frames closed ${device.queues.all { it.closed }}"
    }

    @Test
    fun aWindowShownAsTheProbeIsCancelledIsClosedOnTheFirstRequestAndOnARetry() =
        runTest {
            val first = cancelledAsTheWindowShows(refusals = 0)
            val retry = cancelledAsTheWindowShows(refusals = 1)

            val after = "closed 1, windows left 0, probe display released [11], frames closed true"
            assertEquals(
                listOf("first: requests 1, $after", "retry: requests 2, $after"),
                listOf("first: $first", "retry: $retry"),
            )
        }
}
