package dev.phoneagent.app.server

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskStatus
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.protocol.ClientConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Runs the MCP server ([ToolServerHub.serve]) while its setting is on: a foreground service of type
 * `specialUse` whose notification says what the server does (the address it listens on, paused,
 * the port taken, no computer paired) and offers Turn off; while the server listens, Pause too, or
 * Allow again once the user has paused the computer; paused while the server does not listen
 * (the port taken, no computer paired, the settings unreadable), it says so too and offers Allow
 * again ([ToolServerHub.kept]). While that pause could not be saved, it says that too
 * ([KeptPause.unsaved]). While a task the computer started with
 * `task_run` works, it offers Stop for that task instead of Pause: the task stops and the computer
 * is paused, which the notification says once the task has stopped. While that task opens, before
 * its id is known, its Stop names it by its number ([TaskView.started]) instead, and stops it as the
 * chat's Stop does then: once it is open, before it is given its command.
 *
 * Started from a visible screen of the app only ([start]): the computer page when the setting is
 * turned on, and the app when it opens with the setting on; never at boot. It stops itself once
 * the setting is off and the server has closed ([ToolServerHub.settling]); while it closes, the
 * service says so. Whatever closes a start of the server (the setting turned off, the pairing
 * changed or removed, the port or the screenshots changed), the service holds its wake lock until
 * the start has closed. When it goes away for any reason, the server closes:
 * every connection is dropped and the computer's tool task ends as a shutdown. The service lets go
 * of its wake lock at once and does not wait for that closing (on the main thread, which the
 * closing needs); the closing holds a wake lock of its own for [SHUTDOWN_MS] at most.
 *
 * While the chat shows a task of the computer's that has work ([TaskView.busy]: for its tool task,
 * a call queued or running; for one it started with `task_run`, as for the chat's), the service
 * holds a partial wake lock, renewed on every change of the task for [WAKE_MS] ([RUN_WAKE_MS] for
 * one it started), and the notification says what the task waits for. A tool task that waits for
 * the computer's next call has no work, and the phone may sleep meanwhile. The app's own tasks are
 * [dev.phoneagent.app.service.TaskService]'s.
 *
 * The notification is posted again only when what it says changes.
 */
class ToolServerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var serving: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock

    /** What the notification last posted says. */
    private var posted: Shown? = null

    override fun onCreate() {
        super.onCreate()
        val power = checkNotNull(getSystemService(PowerManager::class.java)) { "no PowerManager" }
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply { setReferenceCounted(false) }
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat
                .Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.toolserver_channel))
                .build(),
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val hub = ToolServerHub.of(this)
        val tasks = Tasks.of(this)
        when (intent?.action) {
            ACTION_TURN_OFF -> scope.launch { turnOff(hub) }
            ACTION_ALLOW -> hub.allow()
            ACTION_PAUSE -> pause(hub, tasks)
            ACTION_STOP_TASK -> stopTask(tasks, intent)
        }
        // Every start through startForegroundService must reach startForeground, even a turn-off.
        val shown =
            Shown.of(hub.state.value, tasks.view.value, hub.kept.paused.value == true, hub.kept.unsaved.value)
        ServiceCompat.startForeground(this, NotificationIds.TOOL_SERVER, notification(shown), FOREGROUND_TYPE)
        posted = shown
        if (serving == null) {
            serving =
                scope.launch {
                    launch { hub.serve() }
                    combine(
                        hub.state,
                        tasks.view,
                        hub.settling,
                        hub.kept.paused,
                        hub.kept.unsaved,
                    ) { state, view, settling, paused, unsaved ->
                        shown(state, view, settling, Shown.of(state, view, paused == true, unsaved))
                    }.collect()
                }
        }
        return START_NOT_STICKY
    }

    private fun shown(
        state: ServerState,
        view: TaskView,
        settling: Boolean,
        next: Shown,
    ) {
        if (state == ServerState.Off && !settling) {
            if (wakeLock.isHeld) wakeLock.release()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (settling || (view.origin != TaskOrigin.CHAT && view.busy)) {
            wakeLock.acquire(if (view.origin == TaskOrigin.RUN) RUN_WAKE_MS else WAKE_MS)
        } else if (wakeLock.isHeld) {
            wakeLock.release()
        }
        if (next == posted) return
        val manager = NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) {
            @Suppress("MissingPermission") // Checked just above; without it the service runs unseen.
            manager.notify(NotificationIds.TOOL_SERVER, notification(next))
            posted = next
        }
    }

    /**
     * Pauses the computer ([ToolServerHub.pause]); while a task it started works (a Pause posted
     * before it did), stops that task too, as its Stop would ([stopTask]).
     */
    private fun pause(
        hub: ToolServerHub,
        tasks: TaskController,
    ) {
        val view = tasks.view.value
        // Undispatched: the pause is asked for before this returns, also while it waits for the
        // computer's tasks.
        if (view.origin == TaskOrigin.RUN && view.busy) {
            tasks.stop()
        } else {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { hub.pause() }
        }
    }

    /**
     * Stops the task the computer started that [intent] names, by its id or, from a Stop posted
     * while it opened, by its number ([TaskView.started]), and pauses the computer
     * ([TaskController.stop]), when the chat still shows that task: while it opens, the stop is
     * kept until it is open. Else (another task, none valid) nothing.
     */
    private fun stopTask(
        tasks: TaskController,
        intent: Intent,
    ) {
        val view = tasks.view.value
        if (view.origin != TaskOrigin.RUN) return
        val named = stoppedTaskOf(intent)
        val shown = if (named != null) view.task == named else view.started == stoppedStartOf(intent)
        if (shown) tasks.stop()
    }

    override fun onDestroy() {
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private fun notification(shown: Shown): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val text = shown.port?.let { getString(shown.text, it) } ?: getString(shown.text)
        val builder =
            NotificationCompat
                .Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_task_notification)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        val below =
            listOfNotNull(
                R.string.toolserver_still_paused.takeIf { shown.stillPaused },
                R.string.toolserver_pause_unsaved.takeIf { shown.pauseUnsaved },
            )
        if (below.isNotEmpty()) {
            val lines = listOf(text) + below.map { getString(it) }
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
        }
        if (shown.allow) builder.addAction(0, getString(R.string.toolserver_allow), action(ACTION_ALLOW, ALLOW_REQUEST))
        if (shown.pause) builder.addAction(0, getString(R.string.toolserver_pause), action(ACTION_PAUSE, PAUSE_REQUEST))
        val stopped =
            shown.stop?.let { Uri.fromParts(TASK_SCHEME, it.value, null) }
                ?: shown.stopStarted?.let { Uri.fromParts(STARTED_SCHEME, it.toString(), null) }
        stopped?.let { data ->
            builder.addAction(0, getString(R.string.toolserver_stop_task), action(ACTION_STOP_TASK, STOP_REQUEST, data))
        }
        builder.addAction(0, getString(R.string.toolserver_turn_off), action(ACTION_TURN_OFF, TURN_OFF_REQUEST))
        return builder.build()
    }

    /** An action's intent: [name], with [data] (so that each task's Stop has an intent of its own). */
    private fun action(
        name: String,
        code: Int,
        data: Uri? = null,
    ): PendingIntent =
        PendingIntent.getService(
            this,
            code,
            Intent(this, ToolServerService::class.java).setAction(name).setData(data),
            PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * What the notification says: [text], with [port] as its argument when not `null`, and whether
     * it offers Allow again (while the computer is paused), Pause (while the server listens and
     * the computer is allowed), or Stop for the task the computer started [stop] (while it works),
     * or for the one it started numbered [stopStarted] ([TaskView.started]) while that one opens
     * and its id is not known. [stillPaused]: the computer is paused while the server does not
     * listen, which it says below [text], offering Allow again. [pauseUnsaved]: the computer is
     * paused and that could not be saved, which it says below too.
     */
    internal data class Shown(
        @param:StringRes val text: Int,
        val port: Int? = null,
        val allow: Boolean = false,
        val pause: Boolean = false,
        val stop: TaskId? = null,
        val stopStarted: Int? = null,
        val stillPaused: Boolean = false,
        val pauseUnsaved: Boolean = false,
    ) {
        companion object {
            /**
             * What it says for [state] while the chat shows [view]: what a task of the computer's
             * waits for (saying so of a card whose send cannot be checked,
             * [TaskView.waitsUnverifiable]), or that it works, while the server listens; else what
             * the server does.
             * While a task the computer started works, it offers Stop for that task in place of
             * Pause, by its id, or by its number while it opens and its id is not known: stopping
             * it pauses the computer too. Paused, the computer is told paused only once such a
             * task has stopped; till then, that it stops. [paused]: the user paused the computer,
             * told as for [of] while the server does not listen.
             */
            fun of(
                state: ServerState,
                view: TaskView,
                paused: Boolean = false,
            ): Shown {
                val listening = state as? ServerState.Listening
                val run = view.origin == TaskOrigin.RUN
                val text =
                    when {
                        run && view.status == TaskStatus.WORKING && view.retryingModel -> R.string.chat_model_retrying
                        view.origin == TaskOrigin.CHAT -> null
                        view.waitsUnverifiable -> R.string.task_waiting_unverifiable
                        else -> taskText(view.status)
                    }
                val port = listening?.port?.takeIf { text == R.string.toolserver_working }
                return when {
                    listening == null || text == null -> of(state, paused)
                    listening.paused && run -> Shown(R.string.toolserver_task_stopping)
                    listening.paused -> byState(state)
                    run -> Shown(text, port, stop = view.task, stopStarted = view.started.takeIf { view.task == null })
                    else -> Shown(text, port, pause = true)
                }
            }

            /**
             * What it says for [state] while the chat shows [view] and the computer is [paused] or
             * not; paused, also that this could not be saved when [unsaved], but for the setting
             * off, which ends the service.
             */
            fun of(
                state: ServerState,
                view: TaskView,
                paused: Boolean,
                unsaved: Boolean,
            ): Shown = of(state, view, paused).copy(pauseUnsaved = paused && unsaved && state != ServerState.Off)

            private fun taskText(status: TaskStatus): Int? =
                when (status) {
                    TaskStatus.WAITING_ANSWER -> R.string.task_waiting_user
                    TaskStatus.WAITING_HANDOFF -> R.string.task_waiting_handoff
                    TaskStatus.WAITING_UNLOCK -> R.string.task_waiting_lock
                    TaskStatus.STARTING, TaskStatus.WORKING -> R.string.toolserver_working
                    TaskStatus.IDLE -> null
                }

            /**
             * What it says for [state]; while [paused] and the server does not listen (but for
             * the setting off, which ends the service), also that the computer is still paused,
             * offering Allow again.
             */
            fun of(
                state: ServerState,
                paused: Boolean = false,
            ): Shown =
                byState(state).let {
                    if (paused && state !is ServerState.Listening && state != ServerState.Off) {
                        it.copy(allow = true, stillPaused = true)
                    } else {
                        it
                    }
                }

            /** What it says for [state], paused or not as it says. */
            private fun byState(state: ServerState): Shown =
                when (state) {
                    ServerState.Starting -> {
                        Shown(R.string.toolserver_starting)
                    }

                    ServerState.Off -> {
                        Shown(R.string.toolserver_closing)
                    }

                    ServerState.SettingsBroken -> {
                        Shown(R.string.toolserver_settings_broken)
                    }

                    ServerState.Unpaired -> {
                        Shown(R.string.toolserver_unpaired)
                    }

                    is ServerState.PortTaken -> {
                        Shown(R.string.toolserver_port_taken, state.port)
                    }

                    is ServerState.Listening -> {
                        if (state.paused) {
                            Shown(R.string.toolserver_paused, state.port, allow = true)
                        } else {
                            Shown(R.string.toolserver_listening, state.port, pause = true)
                        }
                    }
                }
        }
    }

    companion object {
        /** Turns the setting off, which stops the server and the service. */
        const val ACTION_TURN_OFF: String = "dev.phoneagent.action.TURN_OFF_TOOLSERVER"

        /** Allows the computer's calls again after the user paused them. */
        const val ACTION_ALLOW: String = "dev.phoneagent.action.ALLOW_TOOLSERVER"

        /**
         * Pauses the computer's calls until the user allows them again: through the server's tasks
         * ([ToolServerHub.pause]), never through the task the chat shows, but for a task the
         * computer started that works, which is stopped too ([ACTION_STOP_TASK]).
         */
        const val ACTION_PAUSE: String = "dev.phoneagent.action.PAUSE_TOOLSERVER"

        /**
         * Stops the task the computer started that the intent's data names (by its id, or by its
         * number while it opens), and pauses the computer's calls until the user allows them
         * again, when the chat still shows that task.
         */
        const val ACTION_STOP_TASK: String = "dev.phoneagent.action.STOP_COMPUTER_TASK"

        private const val TAG = "PhoneAgentServer"
        private const val CHANNEL = "toolserver"

        /** The request codes of the notification's actions, one each so their intents stay apart. */
        private const val ALLOW_REQUEST = 1
        private const val TURN_OFF_REQUEST = 2
        private const val PAUSE_REQUEST = 3
        private const val STOP_REQUEST = 4
        private const val WAKE_TAG = "PhoneAgent:computer"
        private const val MARGIN_MS = 10 * 60_000L

        /**
         * How long the wake lock is held from the last change of the computer's task: longer than
         * a computer's call waits for the user on the phone.
         */
        internal const val WAKE_MS: Long = ClientConfig.DEFAULT_WAIT_FOR_USER_MS + MARGIN_MS

        /**
         * How long the wake lock is held from the last change of a task the computer started
         * (`task_run`): longer than any wait of the app's tasks for the user ([LoopConfig] defaults).
         */
        internal val RUN_WAKE_MS: Long =
            maxOf(
                LoopConfig.DEFAULT_CONFIRM_TIMEOUT_MS,
                LoopConfig.DEFAULT_QUESTION_TIMEOUT_MS,
                LoopConfig.DEFAULT_HANDOFF_TIMEOUT_MS,
            ) + MARGIN_MS

        private val FOREGROUND_TYPE =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }

        /** Starts the service from a visible screen of the app (the only place a foreground service may start). */
        internal fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ToolServerService::class.java))
        }

        /** Turns the setting off in [hub]'s store; the defaults, off, when the settings cannot be read. */
        private suspend fun turnOff(hub: ToolServerHub) {
            try {
                hub.update { it.copy(enabled = false) }
            } catch (failed: IOException) {
                // The server keeps running; the user can turn it off on the computer page.
                Log.w(TAG, "cannot turn the server off (${failed.javaClass.name})")
            }
        }
    }
}

private const val TASK_SCHEME = "phoneagent-task"
private const val STARTED_SCHEME = "phoneagent-started"

/**
 * The task the intent of a notification's Stop names, from its data (the task in its
 * scheme-specific part); `null` when it names no valid task. A boundary: the intent comes back
 * through the system.
 */
internal fun stoppedTaskOf(intent: Intent): TaskId? {
    val data = intent.data?.takeIf { it.scheme == TASK_SCHEME } ?: return null
    return try {
        TaskId(data.schemeSpecificPart.orEmpty())
    } catch (
        @Suppress("SwallowedException") invalid: IllegalArgumentException,
    ) {
        // Not one of the app's own intents: nothing to stop.
        null
    }
}

/**
 * The number of the task the computer started ([TaskView.started]) that the intent of a Stop posted
 * while that task opened names, from its data; `null` when it names none. A boundary as for
 * [stoppedTaskOf]. The numbers count anew in each process, as the notification posting them does.
 */
internal fun stoppedStartOf(intent: Intent): Int? =
    intent.data
        ?.takeIf { it.scheme == STARTED_SCHEME }
        ?.schemeSpecificPart
        ?.toIntOrNull()
