package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.server.ToolServerService.Shown
import dev.phoneagent.app.task.FakeExternal
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.RunStart
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOptions
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientConfig
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The server's service keeps the phone awake while a task of the computer's has work (its tool
 * task, or one it started), and its notification says what that task waits for.
 */
@RunWith(AndroidJUnit4::class)
class ToolServerWakeLockTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
    private val slot = RecordingSlot()
    private val hub = ToolServerHub(context, store, slot)
    private val port = freePort()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val phone = FakeTask()
    private val computer = FakeTask(id = TaskId("test-pc-1"))
    private val external = FakeExternal()
    private val tasks = TaskController(scope) { _, _ -> phone.started }
    private var service: ServiceController<ToolServerService>? = null

    @Before
    fun install() {
        ToolServerHub.install(context, hub)
        Tasks.install(context, tasks)
        tasks.serve(external)
        store.save(ToolServerSettings(enabled = true, port = port))
        store.pair(digestOf(TOKEN))
    }

    @After
    fun destroy() {
        service?.destroy()
        awaitUntil("the server closed") { !hub.serving }
        scope.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun started(): ServiceController<ToolServerService> =
        Robolectric
            .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
            .create()
            .startCommand(0, 1)
            .also {
                service = it
                idle()
                awaitUntil("listening shown, was ${text()}") { text() == listening() }
            }

    private fun lock(): PowerManager.WakeLock = checkNotNull(ShadowPowerManager.getLatestWakeLock()) { "no wake lock" }

    private fun text(): String? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .getNotification(NotificationIds.TOOL_SERVER)
            ?.extras
            ?.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()

    private fun listening() = context.getString(R.string.toolserver_listening, port)

    private fun working() = context.getString(R.string.toolserver_working, port)

    private fun actions(): List<String> =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .getNotification(NotificationIds.TOOL_SERVER)
            ?.actions
            .orEmpty()
            .map { it.title.toString() }

    /** The computer's task takes the slot and is shown, waiting for the computer's next call. */
    private fun claimed() {
        assertTrue(runBlocking { tasks.claimForClient(TaskId("test-pc-1"), computer) })
        external.latest.value = computer.run
        computer.run.phase.value = Phase.Running(1, 1)
        idle()
    }

    private fun callRuns(on: Boolean) {
        external.working.value = on
        idle()
    }

    /** A task the computer started with "open settings" is shown, its command not taken yet. */
    private fun ranForTheComputer() {
        val start = runBlocking { tasks.run("open settings", TaskOptions(unattended = true)) }
        assertTrue("started: $start", start is RunStart.Started)
        idle()
    }

    @Test
    fun aCallQueuedOrRunningHoldsTheLockAndWaitingForTheNextCallDoesNot() {
        started()
        claimed()
        assertFalse("waiting for the computer", lock().isHeld)
        assertEquals("PhoneAgent:computer", shadowOf(lock()).tag)
        callRuns(true)
        assertTrue("a call runs", lock().isHeld)
        assertEquals(working(), text())
        callRuns(false)
        assertFalse("waiting for the computer again", lock().isHeld)
        assertEquals(listening(), text())
    }

    @Test
    fun theWorkOfTasksNoLongerServedHoldsNoLock() {
        started()
        claimed()
        callRuns(true)
        assertTrue("a call runs", lock().isHeld)
        tasks.serve(null)
        idle()
        assertFalse("the tasks of a closed server", lock().isHeld)
        assertEquals(listening(), text())
    }

    @Test
    fun thePhonesOwnTaskHoldsNoLockHere() {
        started()
        tasks.send("open settings")
        idle()
        assertTrue("the phone's task works", tasks.view.value.busy)
        assertFalse(lock().isHeld)
        assertEquals(listening(), text())
    }

    @Test
    fun aTaskTheComputerStartedHoldsTheLockWhileItHasWorkAndItSaysWhatTheTaskWaitsFor() {
        started()
        ranForTheComputer()
        assertTrue("its command is on its way", lock().isHeld)
        assertEquals(working(), text())

        phone.run.phase.value = Phase.Running(1, 1)
        phone.append(TurnStarted(1))
        phone.append(command("open settings"))
        phone.run.phase.value = Phase.Waiting(WaitReason.USER, PromptId("prompt-1"))
        idle()
        assertTrue(lock().isHeld)
        assertEquals(context.getString(R.string.task_waiting_user), text())

        phone.append(TurnEnded(1, TurnEndReason.COMPLETED))
        phone.run.phase.value = Phase.Done
        idle()
        assertFalse("done", lock().isHeld)
        assertEquals(listening(), text())
    }

    @Test
    fun aTaskTheComputerStartedKeepsTheLockAsLongAsTheAppsTasksWaitForTheUser() {
        val longest =
            maxOf(
                LoopConfig.DEFAULT_CONFIRM_TIMEOUT_MS,
                LoopConfig.DEFAULT_QUESTION_TIMEOUT_MS,
                LoopConfig.DEFAULT_HANDOFF_TIMEOUT_MS,
            )
        assertTrue(ToolServerService.RUN_WAKE_MS > longest)
        started()
        ranForTheComputer()
        ShadowSystemClock.advanceBy(Duration.ofMillis(ToolServerService.WAKE_MS + 1))
        assertTrue("past a tool task's time", lock().isHeld)
        ShadowSystemClock.advanceBy(Duration.ofMillis(ToolServerService.RUN_WAKE_MS - ToolServerService.WAKE_MS))
        assertFalse("lapsed", lock().isHeld)
    }

    @Test
    fun theLockLapsesWithoutAChangeAndEveryChangeRenewsIt() {
        started()
        claimed()
        callRuns(true)
        val times = shadowOf(lock()).timesHeld
        ShadowSystemClock.advanceBy(Duration.ofMillis(ToolServerService.WAKE_MS - 1))
        assertTrue(lock().isHeld)
        computer.append(TurnStarted(1))
        idle()
        assertEquals("renewed", times + 1, shadowOf(lock()).timesHeld)
        ShadowSystemClock.advanceBy(Duration.ofMillis(ToolServerService.WAKE_MS - 1))
        assertTrue("held from the change on", lock().isHeld)
        ShadowSystemClock.advanceBy(Duration.ofMillis(2))
        assertFalse("lapsed", lock().isHeld)
    }

    @Test
    fun aTaskTheComputerStartedKeepsTheLockThroughTheLongestModelRequestAndRetryWait() {
        // A request records nothing until it ends: the lease covers the longest request after the
        // longest wait before a retry, both from the last record (request/retry or the step's start).
        val longest = LoopConfig.MAX_MODEL_REQUEST_DEADLINE_MS + RetryInterceptor.DEFAULT_MAX_RETRY_AFTER_MS
        assertTrue("$longest ms > ${ToolServerService.RUN_WAKE_MS} ms", ToolServerService.RUN_WAKE_MS >= longest)
    }

    @Test
    fun theLockOutlastsTheLongestWaitForTheUser() {
        assertTrue(ToolServerService.WAKE_MS > ClientConfig().waitForUserMs)
    }

    @Test
    fun itSaysWhatTheComputersTaskWaitsForAndStaysAwakeMeanwhile() {
        started()
        claimed()
        callRuns(true)
        val reasons =
            listOf(
                Phase.Waiting(WaitReason.USER, PromptId("test-prompt-1")),
                Phase.Waiting(WaitReason.HANDOFF, PromptId("test-prompt-2")),
                Phase.Waiting(WaitReason.LOCK, null),
            )
        val shown =
            reasons.map { waiting ->
                computer.run.phase.value = waiting
                idle()
                text() to lock().isHeld
            }
        assertEquals(
            listOf(
                context.getString(R.string.task_waiting_user) to true,
                context.getString(R.string.task_waiting_handoff) to true,
                context.getString(R.string.task_waiting_lock) to true,
            ),
            shown,
        )
        assertEquals(
            "waiting, it can be paused",
            listOf(context.getString(R.string.toolserver_pause), context.getString(R.string.toolserver_turn_off)),
            actions(),
        )
    }

    @Test
    fun pausedItSaysSoWhateverTheTaskDoes() {
        started()
        claimed()
        callRuns(true)
        runBlocking { checkNotNull(slot.served) { "the computer's tasks are served" }.pause() }
        awaitUntil("paused shown, was ${text()}") { text() == context.getString(R.string.toolserver_paused, port) }
    }

    @Test
    fun turningOffReleasesTheLock() {
        val controller = started()
        claimed()
        callRuns(true)
        assertTrue(lock().isHeld)
        controller.get().onStartCommand(
            Intent(context, ToolServerService::class.java).setAction(ToolServerService.ACTION_TURN_OFF),
            0,
            2,
        )
        awaitUntil("released") { !lock().isHeld }
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
    }

    @Test
    fun whatItSaysOfTheTaskDependsOnTheServerListening() {
        val computers = TaskView(origin = TaskOrigin.COMPUTER, working = true)
        val states =
            listOf(
                ServerState.Starting,
                ServerState.PortTaken(PORT),
                ServerState.Listening(PORT, paused = true),
                ServerState.Listening(PORT, paused = false),
            )
        assertEquals(
            listOf(
                Shown(R.string.toolserver_starting),
                Shown(R.string.toolserver_port_taken, PORT),
                Shown(R.string.toolserver_paused, PORT, allow = true),
                Shown(R.string.toolserver_working, PORT, pause = true),
            ),
            states.map { Shown.of(it, computers) },
        )
        val phones = TaskView(queued = 1)
        val listening = ServerState.Listening(PORT, paused = false)
        assertEquals(Shown(R.string.toolserver_listening, PORT, pause = true), Shown.of(listening, phones))
    }

    @Test
    fun goingReleasesTheLock() {
        val controller = started()
        claimed()
        callRuns(true)
        assertTrue(lock().isHeld)
        controller.destroy()
        service = null
        assertFalse(lock().isHeld)
    }
}

private const val PORT = 29_470
