@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.StorageAppender
import dev.phoneagent.core.ports.StoragePath
import dev.phoneagent.core.ports.StoragePort
import dev.phoneagent.core.protocol.ClientRig.Companion.call
import dev.phoneagent.core.testing.FakeTool
import dev.phoneagent.core.tool.RiskClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * A task being opened ([ClientTasks.opening]): from before the launcher is asked until the task is
 * open, or until its opening came to nothing; a task the launcher built that does not open is
 * given back ([ClientLauncher.withdraw]).
 */
class ClientOpeningTest {
    private val taps = FakeTool("phone_tap", risk = RiskClass.WRITE)

    /** Session storage whose log creations wait for [gate] and then, while [failing], fail. */
    private class Creations {
        var gate: CompletableDeferred<Unit>? = null
        var failing = false
        var waiting = 0

        fun over(inner: StoragePort): StoragePort =
            object : StoragePort by inner {
                override suspend fun openAppender(path: StoragePath): StorageAppender {
                    waiting += 1
                    gate?.await()
                    if (failing) throw IOException("test: no room for the log")
                    return inner.openAppender(path)
                }
            }
    }

    @Test
    fun `opening holds from before the launcher is asked until the task is open`() =
        runTest {
            val creations = Creations().apply { gate = CompletableDeferred() }
            val rig = ClientRig(this, listOf(taps), sessionStorage = creations::over)
            val seen = mutableListOf<Boolean>()
            rig.onLaunch = { seen += rig.tasks.opening }
            assertFalse(rig.tasks.opening, "nothing opens before the first call")

            val first = async { rig.tasks.submit(call("phone_tap")) }
            runCurrent()
            assertEquals(listOf(true), seen, "as the launcher is asked")
            assertEquals(1, creations.waiting, "its log being created")
            assertTrue(rig.tasks.opening, "while its loop starts")
            assertNull(rig.tasks.openTask)

            creations.gate?.complete(Unit)
            first.await()
            assertFalse(rig.tasks.opening, "open")
            assertEquals(TaskId("pc-1"), rig.tasks.openTask)
            assertEquals(emptyList<ClientLaunch>(), rig.withdrawn)
        }

    @Test
    fun `a task whose loop cannot start is withdrawn, and the next call opens one`() =
        runTest {
            val creations = Creations().apply { failing = true }
            val rig = ClientRig(this, listOf(taps), sessionStorage = creations::over)

            val failure =
                try {
                    rig.tasks.submit(call("phone_tap"))
                    null
                } catch (failed: IOException) {
                    failed
                }
            assertTrue(failure != null, "the opening's failure reaches the caller")
            assertEquals(rig.launches, rig.withdrawn, "the task built is given back")
            assertFalse(rig.tasks.opening)
            assertNull(rig.tasks.openTask)

            creations.failing = false
            rig.tasks.submit(call("phone_tap", 2))
            assertEquals(TaskId("pc-2"), rig.tasks.openTask)
            assertEquals(1, rig.withdrawn.size, "the task that opened is not given back")
        }

    @Test
    fun `a task whose call is cancelled while it opens is withdrawn`() =
        runTest {
            val creations = Creations().apply { gate = CompletableDeferred() }
            val rig = ClientRig(this, listOf(taps), sessionStorage = creations::over)

            val first = async { rig.tasks.submit(call("phone_tap")) }
            runCurrent()
            assertTrue(rig.tasks.opening)
            first.cancel()
            runCurrent()

            assertEquals(rig.launches, rig.withdrawn)
            assertFalse(rig.tasks.opening)
            assertNull(rig.tasks.openTask)
        }

    @Test
    fun `no task opens while the slot is taken, and nothing is withdrawn`() =
        runTest {
            val rig = ClientRig(this, listOf(taps))
            rig.slotTaken = true

            rig.tasks.submit(call("phone_tap"))
            assertFalse(rig.tasks.opening)
            assertNull(rig.tasks.openTask)
            assertEquals(emptyList<ClientLaunch>(), rig.withdrawn)
        }
}
