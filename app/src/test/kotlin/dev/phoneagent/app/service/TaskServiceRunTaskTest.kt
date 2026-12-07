package dev.phoneagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager

/**
 * The chat's service and a task the computer starts (`task_run`): its opening and its command on
 * the way to its first turn are the computer's work, not the phone's, so the service neither keeps
 * them, nor stops them as it goes away or from its notification. The phone's own task, in the same
 * windows, still is the service's.
 */
@OptIn(ExperimentalCoroutinesApi::class) // getCompleted
@RunWith(AndroidJUnit4::class)
class TaskServiceRunTaskTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phone = FakeTask(id = TaskId("test-phone"))
    private val computer = FakeTask(id = TaskId("test-run"))

    /** Holds the opening of the phone's task while set. */
    private var phoneGate: CompletableDeferred<Unit>? = null

    /** Holds the opening of the computer's task while set. */
    private var runGate: CompletableDeferred<Unit>? = null
    private val tasks =
        TaskController(scope) { _, options ->
            if (options == TaskOptions()) {
                phoneGate?.await()
                phone.started
            } else {
                runGate?.await()
                computer.started
            }
        }

    @Before
    fun install() {
        Tasks.install(context, tasks)
        tasks.serve(FakeExternal())
    }

    @After
    fun end() {
        scope.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun shownText(): String? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .getNotification(NotificationIds.TASK)
            ?.extras
            ?.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()

    /** The service, started for the phone's task with work, which then finished its turn: it let go. */
    private fun serviceThatLetGo(): ServiceController<TaskService> {
        tasks.send("a")
        idle()
        val service =
            Robolectric
                .buildService(TaskService::class.java, Intent(context, TaskService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
        phone.append(TurnStarted(1))
        phone.append(command("a"))
        phone.append(TurnEnded(1, TurnEndReason.COMPLETED))
        phone.run.phase.value = Phase.Done
        idle()
        assertTrue("the service let go", shadowOf(service.get()).isStoppedBySelf)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        return service
    }

    /** The computer's `task_run`, the phone's done task leaving for it. */
    private fun runForTheComputer(): Deferred<RunStart> {
        val call = scope.async { tasks.run("open settings", TaskOptions(unattended = true)) }
        idle()
        phone.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()
        assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
        return call
    }

    @Test
    fun goneWhileATaskTheComputerStartedOpensItLeavesItToOpenAndTakeItsCommand() {
        val service = serviceThatLetGo()
        runGate = CompletableDeferred()
        val call = runForTheComputer()
        assertTrue("opening", tasks.view.value.starting)

        service.destroy()
        idle()
        runGate?.complete(Unit)
        idle()

        assertTrue(call.getCompleted() is RunStart.Started)
        assertEquals(emptyList<StopCause>(), computer.run.stops)
        assertEquals(listOf("open settings"), computer.run.followups)
    }

    @Test
    fun goneWhileATaskTheComputerStartedHasItsCommandOnTheWayItLeavesItAlone() {
        val service = serviceThatLetGo()
        val call = runForTheComputer()
        assertTrue(call.getCompleted() is RunStart.Started)
        assertFalse(tasks.view.value.starting)
        assertEquals("its command not taken into a turn yet", 1, tasks.view.value.handed)

        service.destroy()
        idle()

        assertEquals(emptyList<StopCause>(), computer.run.stops)
    }

    @Test
    fun stillUpAsATaskTheComputerStartedOpensItNeitherKeepsItNorStopsIt() {
        val service = serviceThatLetGo()
        assertNull("its notification gone", shownText())
        runGate = CompletableDeferred()
        runForTheComputer()
        assertTrue("opening", tasks.view.value.starting)
        assertFalse("no lock taken for it", ShadowPowerManager.getLatestWakeLock().isHeld)

        runGate?.complete(Unit)
        idle()
        assertEquals("its command on the way", 1, tasks.view.value.handed)
        assertFalse("no lock taken for it", ShadowPowerManager.getLatestWakeLock().isHeld)
        assertNull("nothing posted for it", shownText())

        service.get().onStartCommand(Intent(context, TaskService::class.java).setAction(TaskService.ACTION_STOP), 0, 2)
        idle()
        assertEquals("a stop from the service's notification stops nothing", emptyList<StopCause>(), computer.run.stops)
        service.destroy()
    }

    @Test
    fun whileTakingTheSlotBackThePhoneDoesNotShowTheComputersRetry() {
        val service = serviceThatLetGo()
        val call = runForTheComputer()
        assertTrue(call.getCompleted() is RunStart.Started)
        computer.run.phase.value = Phase.Running(1, 1)
        computer.append(TurnStarted(1))
        computer.append(command("open settings"))
        computer.append(RequestRetry(2, 0, ModelErrorKind.NETWORK))
        idle()

        tasks.send("phone command")
        idle()
        assertEquals(TaskOrigin.RUN, tasks.view.value.origin)
        assertTrue(tasks.view.value.retryingModel)
        assertEquals(1, tasks.view.value.queued)
        service.get().onStartCommand(Intent(context, TaskService::class.java), 0, 2)
        idle()
        assertEquals(context.getString(R.string.task_running), shownText())
        service.destroy()
    }

    @Test
    fun goneWhileThePhonesOwnTaskOpensItStopsItAsAShutdown() {
        phoneGate = CompletableDeferred()
        tasks.send("a")
        idle()
        assertTrue("opening", tasks.view.value.starting)
        val service =
            Robolectric
                .buildService(TaskService::class.java, Intent(context, TaskService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
        assertTrue("its lock held", ShadowPowerManager.getLatestWakeLock().isHeld)

        service.destroy()
        idle()
        phoneGate?.complete(Unit)
        idle()

        assertEquals(listOf(StopCause.SHUTDOWN), phone.run.stops)
    }

    @Test
    fun goneWhileThePhonesOwnTaskHasItsCommandOnTheWayItStopsItAsAShutdown() {
        tasks.send("a")
        idle()
        assertEquals("its command not taken into a turn yet", 1, tasks.view.value.handed)
        assertEquals(TaskOrigin.CHAT, tasks.view.value.origin)
        val service =
            Robolectric
                .buildService(TaskService::class.java, Intent(context, TaskService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
        assertTrue("its lock held", ShadowPowerManager.getLatestWakeLock().isHeld)

        service.destroy()
        idle()

        assertEquals(listOf(StopCause.SHUTDOWN), phone.run.stops)
    }
}
