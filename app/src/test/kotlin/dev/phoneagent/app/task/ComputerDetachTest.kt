package dev.phoneagent.app.task

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The slot once the server that served the computer's tasks closes ([TaskController.serve] with
 * `null`), also when its last run has not stopped yet. The cells follow the review probes of the
 * slot (moved here).
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
@RunWith(AndroidJUnit4::class)
class ComputerDetachTest {
    private val id = TaskId("test-computer")
    private val phone = FakeTask(id = TaskId("test-phone"))
    private val computer = FakeTask(id = id)
    private val server = FakeExternal()

    @Test
    fun noComputerWorkIsShownOnceTheServerIsNoLongerServed() =
        runTest(timeout = 10.seconds) {
            val tasks = TaskController(backgroundScope) { phone.started }
            tasks.serve(server)
            assertTrue(tasks.claimForClient(id, computer))
            server.latest.value = computer.run
            computer.run.phase.value = Phase.Running(1, 1)
            server.working.value = true
            runCurrent()
            assertTrue(tasks.view.value.busy)
            tasks.serve(null)
            runCurrent()
            assertFalse("the work of a server no longer served", tasks.view.value.busy)
        }

    @Test
    fun aCommandOnceTheServerIsNoLongerServedWaitsForItsLatestRunToStop() =
        runTest(timeout = 10.seconds) {
            val tasks = TaskController(backgroundScope) { phone.started }
            tasks.serve(server)
            assertTrue(tasks.claimForClient(id, computer))
            val first = computer.run
            val firstLog = CompletableDeferred<Unit>()
            computer.gate = firstLog
            try {
                server.latest.value = first
                runCurrent()
                assertEquals("the chat reads the first run's log", 1, computer.reads)
                first.phase.value = Phase.Stopped(StopCause.USER)
                val latest = FakeRuntime(id)
                latest.phase.value = Phase.Running(1, 1)
                server.latest.value = latest
                tasks.serve(null)
                tasks.send("test-phone-command")
                runCurrent()
                assertTrue("waits for the latest run", phone.run.followups.isEmpty())
                latest.phase.value = Phase.Stopped(StopCause.SHUTDOWN)
                runCurrent()
                assertEquals(listOf("test-phone-command"), phone.run.followups)
            } finally {
                firstLog.complete(Unit)
                runCurrent()
            }
        }

    @Test
    fun aClaimIsRefusedUntilTheLatestRunOfAServerBeforeHasStopped() =
        runTest(timeout = 10.seconds) {
            val tasks = TaskController(backgroundScope) { phone.started }
            tasks.serve(server)
            assertTrue(tasks.claimForClient(id, computer))
            server.latest.value = computer.run
            computer.run.phase.value = Phase.Running(1, 1)
            runCurrent()
            tasks.serve(null)
            tasks.serve(FakeExternal())
            tasks.serve(null)
            tasks.serve(FakeExternal())
            val nextId = TaskId("test-next")
            val next = FakeTask(id = nextId)
            assertFalse("the run before still runs", tasks.claimForClient(nextId, next))
            computer.run.phase.value = Phase.Stopped(StopCause.SHUTDOWN)
            runCurrent()
            assertTrue(tasks.claimForClient(nextId, next))
        }

    @Test
    fun aClaimIsRefusedWhileNoServerIsServed() =
        runTest(timeout = 10.seconds) {
            val tasks = TaskController(backgroundScope) { phone.started }
            assertFalse(tasks.claimForClient(id, computer))
            tasks.serve(server)
            assertTrue(tasks.claimForClient(id, computer))
        }
}
