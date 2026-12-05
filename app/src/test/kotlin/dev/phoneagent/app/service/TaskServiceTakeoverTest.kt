package dev.phoneagent.app.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager

/**
 * The phone's service while the phone takes the slot back from a computer's task: a command sent
 * while the computer's task is still shown waits for that task to stop, and is the phone's work
 * all the while.
 */
@RunWith(AndroidJUnit4::class)
class TaskServiceTakeoverTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val phone = FakeTask(id = TaskId("test-phone"))
    private val computer = FakeTask(id = TaskId("test-computer"))
    private val server = FakeExternal()
    private val tasks =
        TaskController(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) { _, _ -> phone.started }

    @Before
    fun install() {
        Tasks.install(context, tasks)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun started(intent: Intent = Intent(context, TaskService::class.java)): ServiceController<TaskService> =
        Robolectric
            .buildService(TaskService::class.java, intent)
            .create()
            .startCommand(0, 1)
            .also { idle() }

    /** The computer's task holds the slot and is shown, its run in [phase]. */
    private fun computerShown(phase: Phase) {
        tasks.serve(server)
        assertTrue(runBlocking { tasks.claimForClient(TaskId("test-computer"), computer) })
        server.latest.value = computer.run
        computer.run.phase.value = phase
        idle()
        assertEquals(TaskOrigin.COMPUTER, tasks.view.value.origin)
    }

    /** The phone sends a command while the computer's task is shown, and starts its service. */
    private fun commandDuringTakeover(): ServiceController<TaskService> {
        tasks.send("a")
        val service = started()
        assertEquals("still the computer's task shown", TaskOrigin.COMPUTER, tasks.view.value.origin)
        return service
    }

    private fun computerStops() {
        computer.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
    }

    private fun lockHeld() = ShadowPowerManager.getLatestWakeLock()?.isHeld == true

    private fun handoffNotices() =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .filter { it.channelId == HANDOFF_CHANNEL }

    private fun stopAction() = Intent(context, TaskService::class.java).setAction(TaskService.ACTION_STOP)

    @Test
    fun aCommandAfterTheComputersTaskIsDoneKeepsTheServiceAndItsLock() {
        computerShown(Phase.Done)
        val service = commandDuringTakeover()
        assertFalse("kept for the queued command", shadowOf(service.get()).isStoppedBySelf)
        assertTrue("lock held for the queued command", lockHeld())
        computerStops()
        assertEquals(listOf("a"), phone.run.followups)
        assertFalse("kept for the command it runs", shadowOf(service.get()).isStoppedBySelf)
        assertTrue("lock held for the command it runs", lockHeld())
    }

    @Test
    fun theCommandIsNotStoppedAsAShutdownOnceTheComputersTaskHasStopped() {
        computerShown(Phase.Running(1, 1))
        val service = commandDuringTakeover()
        computerStops()
        assertEquals(listOf("a"), phone.run.followups)
        // The system destroys a service that stopped itself, by then on the phone's own task.
        if (shadowOf(service.get()).isStoppedBySelf) service.destroy()
        idle()
        assertEquals("the command runs on", emptyList<StopCause>(), phone.run.stops)
    }

    @Test
    fun theCommandDoesNotRunWithoutTheService() {
        computerShown(Phase.Running(1, 1))
        val service = commandDuringTakeover()
        assertFalse("kept while the command waits", shadowOf(service.get()).isStoppedBySelf)
        computerStops()
        assertEquals(listOf("a"), phone.run.followups)
        assertTrue(tasks.view.value.busy)
        assertFalse("kept while the command runs", shadowOf(service.get()).isStoppedBySelf)
        assertTrue(lockHeld())
    }

    @Test
    fun destroyedWhileTheCommandWaitsItDropsTheCommand() {
        computerShown(Phase.Running(1, 1))
        val service = commandDuringTakeover()
        service.destroy()
        idle()
        computerStops()
        assertEquals("the queued command dropped", emptyList<String>(), phone.run.followups)
        assertFalse(lockHeld())
    }

    @Test
    fun theComputersHandoffIsNotTheServicesToNotifyWhileThePhoneTakesTheSlotBack() {
        val prompt = PromptId("test-handoff")
        computerShown(Phase.Running(1, 1))
        computer.append(HandoffStarted(prompt, HandoffKind.LOGIN, "do step", ToolCallId("test-call-1")))
        computer.run.phase.value = Phase.Waiting(WaitReason.HANDOFF, prompt)
        idle()
        commandDuringTakeover()
        assertEquals("no handoff notice for the computer's task", emptyList<Any>(), handoffNotices())
    }

    @Test
    fun aStopWhileTheComputersTaskWorksAndThePhoneHasNoCommandPausesNothing() {
        computerShown(Phase.Running(1, 1))
        server.working.value = true
        idle()
        val service = started(stopAction())
        assertEquals("the computer's task not paused", 0, server.pauses)
        assertTrue("its work is not the service's", shadowOf(service.get()).isStoppedBySelf)
        service.destroy()
        idle()
        assertEquals("nor paused as the service is destroyed", 0, server.pauses)
    }

    @Test
    fun aStopWhileTheCommandWaitsDropsTheCommand() {
        computerShown(Phase.Running(1, 1))
        commandDuringTakeover()
        started(stopAction())
        computerStops()
        assertEquals("the queued command dropped", emptyList<String>(), phone.run.followups)
    }
}
