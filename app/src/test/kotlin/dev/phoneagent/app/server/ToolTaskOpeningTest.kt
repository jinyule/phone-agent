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
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskSession
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * The computer's tool task as the server opens it with the app's launcher: once it took the slot
 * and until it is open, the slot is its own, so a `task_run` is told it is taken; a call given up
 * right as it took the slot gives the slot back.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent, getCompleted
@RunWith(AndroidJUnit4::class)
class ToolTaskOpeningTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)

    @Test
    fun aToolTaskThatTookTheSlotKeepsItFromTaskRunAndGivesItBackWhenItsCallIsGivenUp() =
        runTest(timeout = 20.seconds) {
            store.save(ToolServerSettings(enabled = true))
            store.pair(digestOf(TOKEN))
            val lane = StandardTestDispatcher(testScheduler)
            val commanded = FakeTask(id = TaskId("test-run"))
            val controller = TaskController(backgroundScope) { _, _ -> commanded.started }
            var served: ExternalTasks? = null
            val claimed = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            // The claim returns, and its caller waits before it goes on (as withContext may, cancelled).
            val slot =
                object : SharedTaskSlot by controller {
                    override fun serve(
                        tasks: ExternalTasks?,
                        computer: Any?,
                    ): Job? =
                        controller.serve(tasks, computer).also {
                            served =
                                tasks
                        }

                    override suspend fun claimForClient(
                        task: TaskId,
                        shown: TaskSession,
                    ): Boolean =
                        controller.claimForClient(task, shown).also {
                            claimed.complete(Unit)
                            held.await()
                        }
                }
            val parts = FakeParts()
            val hub = ToolServerHub(context, store, slot, lane, lane, parts)
            val serving = launch(lane) { hub.serve() }
            try {
                runCurrent()
                val tasks = checkNotNull(served as? ServerTasks) { "the computer's tasks are served" }
                val opening = async(lane) { tasks.tasks.submit(observeCall()) }
                runCurrent()
                assertTrue("the tool task took the slot", claimed.isCompleted)
                assertEquals(TaskOrigin.COMPUTER, controller.view.value.origin)

                val refused = async { controller.run("open settings", TaskOptions(unattended = true)) }
                runCurrent()
                assertEquals(RunStart.Busy, refused.getCompleted())
                assertEquals(TaskOrigin.COMPUTER, controller.view.value.origin)
                assertEquals(emptyList<String>(), commanded.run.followups)

                opening.cancel()
                runCurrent()
                assertEquals("the slot given back", TaskView(), controller.view.value)
                val started = async { controller.run("open settings", TaskOptions(unattended = true)) }
                runCurrent()
                assertTrue("started: ${started.getCompleted()}", started.getCompleted() is RunStart.Started)
            } finally {
                held.complete(Unit)
                commanded.run.phase.value = Phase.Stopped(StopCause.SERVER_CLOSED)
                runCurrent()
                serving.cancelAndJoin()
            }
        }
}
