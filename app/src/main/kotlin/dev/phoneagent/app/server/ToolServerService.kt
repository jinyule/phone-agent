package dev.phoneagent.app.server

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Runs the MCP server ([ToolServerHub.serve]) while its setting is on: a foreground service of type
 * `specialUse` whose notification says what the server does (the address it listens on, paused,
 * the port taken, no computer paired) and offers Turn off, and Allow again while the user has
 * paused the computer.
 *
 * Started from a visible screen of the app only ([start]): the computer page when the setting is
 * turned on, and the app when it opens with the setting on; never at boot. It stops itself once
 * the setting is off. When it goes away for any reason, the server closes: every connection is
 * dropped and the computer's task ends as a shutdown.
 *
 * The notification is posted again only when what it says changes.
 */
class ToolServerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var serving: Job? = null

    /** What the notification last posted says. */
    private var posted: Shown? = null

    override fun onCreate() {
        super.onCreate()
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
        when (intent?.action) {
            ACTION_TURN_OFF -> scope.launch { turnOff(hub) }
            ACTION_ALLOW -> hub.allow()
        }
        // Every start through startForegroundService must reach startForeground, even a turn-off.
        val shown = Shown.of(hub.state.value)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(shown), FOREGROUND_TYPE)
        posted = shown
        if (serving == null) {
            serving =
                scope.launch {
                    launch { hub.serve() }
                    hub.state.collect(::shown)
                }
        }
        return START_NOT_STICKY
    }

    private fun shown(state: ServerState) {
        if (state == ServerState.Off) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val next = Shown.of(state)
        if (next == posted) return
        val manager = NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) {
            @Suppress("MissingPermission") // Checked just above; without it the service runs unseen.
            manager.notify(NOTIFICATION_ID, notification(next))
            posted = next
        }
    }

    override fun onDestroy() {
        scope.cancel()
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
        val builder =
            NotificationCompat
                .Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_task_notification)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(shown.port?.let { getString(shown.text, it) } ?: getString(shown.text))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (shown.allow) builder.addAction(0, getString(R.string.toolserver_allow), action(ACTION_ALLOW, 1))
        builder.addAction(0, getString(R.string.toolserver_turn_off), action(ACTION_TURN_OFF, 2))
        return builder.build()
    }

    private fun action(
        name: String,
        code: Int,
    ): PendingIntent =
        PendingIntent.getService(
            this,
            code,
            Intent(this, ToolServerService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * What the notification says for a [ServerState]: [text], with [port] as its argument when
     * not `null`, and whether it offers Allow again.
     */
    internal data class Shown(
        @param:StringRes val text: Int,
        val port: Int? = null,
        val allow: Boolean = false,
    ) {
        companion object {
            fun of(state: ServerState): Shown =
                when (state) {
                    ServerState.Starting, ServerState.Off -> {
                        Shown(R.string.toolserver_starting)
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
                            Shown(R.string.toolserver_listening, state.port)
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

        private const val TAG = "PhoneAgentServer"
        private const val CHANNEL = "toolserver"
        private const val NOTIFICATION_ID = 2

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
