package dev.phoneagent.app.server

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.service.HANDOFF_CHANNEL
import dev.phoneagent.app.service.HandoffNotice
import dev.phoneagent.app.setup.PairingNotifier
import dev.phoneagent.app.setup.SetupConfig
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/** The server's notification next to the app's other notifications: none replaces another. */
@RunWith(AndroidJUnit4::class)
class ServerNotificationsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val taskScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var service: ServiceController<ToolServerService>

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun onChannel(channel: String): Notification? =
        shadowOf(context.getSystemService(NotificationManager::class.java))
            .allNotifications
            .singleOrNull { it.channelId == channel }

    private fun serversActions(): List<String> =
        onChannel(SERVER_CHANNEL)?.actions.orEmpty().map { it.title.toString() }

    private val listening by lazy {
        listOf(context.getString(R.string.toolserver_pause), context.getString(R.string.toolserver_turn_off))
    }

    /** The server listens, paired, with its notification up. */
    @Before
    fun serve() {
        val store = ToolServerStore(context.filesDir, context.noBackupFilesDir)
        store.save(ToolServerSettings(enabled = true, port = FAKE_PORT))
        store.pair(digestOf(TOKEN))
        val phone = FakeTask(id = TaskId("test-phone"))
        val tasks = TaskController(taskScope) { _, _ -> phone.started }
        val hub =
            ToolServerHub(context, store, tasks, Dispatchers.Main.immediate, Dispatchers.Main.immediate, FakeParts())
        ToolServerHub.install(context, hub)
        Tasks.install(context, tasks)
        service =
            Robolectric
                .buildService(ToolServerService::class.java, Intent(context, ToolServerService::class.java))
                .create()
                .startCommand(0, 1)
        idle()
        assertEquals("the server's notification is up", listening, serversActions())
    }

    @After
    fun destroy() {
        service.destroy()
        taskScope.cancel()
    }

    @Test
    fun anAskAgainIsPostedWhileTheServerRuns() {
        PairingNotifier(context, SetupConfig()).askAgain(null)
        idle()
        assertNotNull("the pairing ask is posted", onChannel(PairingNotifier.CHANNEL))
        assertEquals("the server's notification is still up", listening, serversActions())
    }

    @Test
    fun anAskLeavesTheServersNotificationUp() {
        PairingNotifier(context, SetupConfig()).ask(null, false)
        idle()
        assertNotNull("the pairing ask is posted", onChannel(PairingNotifier.CHANNEL))
        assertEquals("the server's notification is still up", listening, serversActions())
    }

    @Test
    fun withdrawingTheAskWithdrawsOnlyIt() {
        val notifier = PairingNotifier(context, SetupConfig())
        notifier.ask(null, false)
        idle()
        notifier.withdraw()
        idle()
        assertNull("the pairing ask is withdrawn", onChannel(PairingNotifier.CHANNEL))
        assertEquals("the server's notification is still up", listening, serversActions())
    }

    @Test
    fun aHandoffNoticeAndTheServersNotificationAreBothUp() {
        val handoff = PendingPrompt.Handoff(PromptId("test-handoff"), HandoffKind.LOGIN, "do step")
        HandoffNotice(context).show(TaskId("test-phone"), handoff)
        idle()
        assertNotNull("the handoff notice is posted", onChannel(HANDOFF_CHANNEL))
        assertEquals("the server's notification is still up", listening, serversActions())
        HandoffNotice(context).show(null, null)
        idle()
        assertNull("the handoff notice is withdrawn", onChannel(HANDOFF_CHANNEL))
        assertEquals("the server's notification is still up", listening, serversActions())
    }
}

/** The server's notification channel, as `ToolServerService` names it. */
private const val SERVER_CHANNEL = "toolserver"
