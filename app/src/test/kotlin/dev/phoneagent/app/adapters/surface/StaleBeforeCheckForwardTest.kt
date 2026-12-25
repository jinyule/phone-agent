@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.app.adapters.surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.adapters.screen.LeasedScreen
import dev.phoneagent.app.adapters.screen.SurfaceLeases
import dev.phoneagent.core.ids.SnapshotId
import dev.phoneagent.core.ports.ActionOutcome.StaleReason
import dev.phoneagent.core.ports.ScreenPort
import dev.phoneagent.core.ports.UiAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A task on the agent display has its port under the spill watch and the display's lease: the
 * question before a card reaches the port through both, and its answer comes back. A wrapper that
 * answered "cannot tell" itself would have the user asked for nothing again, and nothing else
 * would show it.
 */
@RunWith(AndroidJUnit4::class)
class StaleBeforeCheckForwardTest {
    @Test
    fun theQuestionBeforeACardReachesTheAgentDisplaysPort() =
        runTest {
            val rig = SpillRig()
            val asked = mutableListOf<Triple<UiAction, SnapshotId?, SnapshotId?>>()
            val port =
                object : ScreenPort by rig.inner {
                    override suspend fun staleBeforeCheck(
                        action: UiAction,
                        on: SnapshotId?,
                        judged: SnapshotId?,
                    ): StaleReason {
                        asked += Triple(action, on, judged)
                        return StaleReason.COVERED
                    }
                }
            val options = SpillWatch.Options(io = StandardTestDispatcher(testScheduler))
            val watch = SpillWatch(port, rig.held, { rig.host }, rig.system, options)

            val answer =
                LeasedScreen(watch, SurfaceLeases())
                    .staleBeforeCheck(rig.tap, SnapshotId("s1"), SnapshotId("s2"))

            assertEquals(StaleReason.COVERED, answer)
            assertEquals(listOf(Triple(rig.tap, SnapshotId("s1"), SnapshotId("s2"))), asked)
        }
}
