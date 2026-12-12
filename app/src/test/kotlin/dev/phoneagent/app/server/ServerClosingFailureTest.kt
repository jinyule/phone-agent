package dev.phoneagent.app.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.ExternalTasks
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.SharedTaskSlot
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.protocol.http.ToolServer
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A start of the server whose closing fails (its server's close throws): the slot is let go all the
 * same, so a task the computer started is stopped and found no more, and the closing is over and
 * its lock let go, before the failure goes on. A failure letting go of the slot after it is added to that failure,
 * not put in its place.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class ServerClosingFailureTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)

    /** What the test's closing throws. */
    private sealed class ClosingFailed(
        message: String,
    ) : RuntimeException(message)

    /** What the test's server close throws. */
    private class CloseFailed : ClosingFailed("test: the server cannot close")

    /** What the test's slot throws as it is served nothing. */
    private class UnserveFailed : ClosingFailed("test: the slot cannot be let go")

    @Test
    fun theSlotIsLetGoAndTheClosingEndsWhenTheServerCannotClose() =
        runTest(timeout = 10.seconds) {
            store.save(ToolServerSettings(enabled = true, screenshots = true))
            store.pair(digestOf(TOKEN))
            val lane = StandardTestDispatcher(testScheduler)
            val task = FakeTask()
            val slot = TaskController(backgroundScope) { _, _ -> task.started }
            val failure = CloseFailed()
            val awake = RecordedAwake()
            val parts =
                object : FakeParts() {
                    override fun close(server: ToolServer): Unit = throw failure

                    override fun closingAwake(context: Context): KeepAwake = awake
                }
            val hub = ToolServerHub(context, store, slot, lane, lane, parts)
            val serving =
                async {
                    try {
                        hub.serve()
                        null
                    } catch (failed: CloseFailed) {
                        failed
                    }
                }
            runCurrent()
            assertEquals(ServerState.Listening(FAKE_PORT, paused = false), hub.state.value)
            val call = async { slot.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertTrue(call.getCompleted() is RunStart.Started)

            store.save(ToolServerSettings(enabled = false))
            runCurrent()
            assertNull("found no more", slot.find(task.id))
            assertEquals(listOf(StopCause.SERVER_CLOSED), task.run.stops)
            assertFalse("the closing is over", hub.settling.value)
            assertEquals("its lock was held", listOf(SHUTDOWN_MS), awake.holds)
            assertFalse("and let go", awake.held)
            assertSame("and its failure goes on", failure, serving.getCompleted())
            task.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
        }

    @Test
    fun aFailureLettingGoOfTheSlotIsAddedToTheCloseFailure() =
        runTest(timeout = 10.seconds) {
            store.save(ToolServerSettings(enabled = true, screenshots = true))
            store.pair(digestOf(TOKEN))
            val lane = StandardTestDispatcher(testScheduler)
            val task = FakeTask()
            val controller = TaskController(backgroundScope) { _, _ -> task.started }
            val unserving = UnserveFailed()
            val slot =
                object : SharedTaskSlot by controller {
                    override fun serve(
                        tasks: ExternalTasks?,
                        computer: Any?,
                    ): Job? {
                        val job = controller.serve(tasks, computer)
                        if (tasks == null) throw unserving
                        return job
                    }
                }
            val failure = CloseFailed()
            val parts =
                object : FakeParts() {
                    override fun close(server: ToolServer): Unit = throw failure
                }
            val hub = ToolServerHub(context, store, slot, lane, lane, parts)
            val serving =
                async {
                    try {
                        hub.serve()
                        null
                    } catch (failed: ClosingFailed) {
                        failed
                    }
                }
            runCurrent()
            val call = async { controller.run("open settings", TaskOptions(unattended = true)) }
            runCurrent()
            assertTrue(call.getCompleted() is RunStart.Started)

            store.save(ToolServerSettings(enabled = false))
            runCurrent()
            task.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
            runCurrent()
            assertNull("let go all the same", controller.find(task.id))
            assertFalse("the closing is over", hub.settling.value)
            val failed = serving.getCompleted()
            assertSame("the close failure goes on", failure, failed)
            assertEquals("with the later one added", listOf<Throwable>(unserving), failed?.suppressed?.toList())
        }
}
