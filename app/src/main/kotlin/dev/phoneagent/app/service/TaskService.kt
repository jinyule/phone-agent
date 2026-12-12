package dev.phoneagent.app.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskStatus
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.LoopConfig
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.session.StopCause
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/**
 * Keeps the process and the CPU up while the phone's own task has work ([TaskView.busy], a task
 * the chat opened; a computer's task, one it started with `task_run` too, also while it opens, is
 * the server's service's, `ToolServerService`): a foreground
 * service of type `specialUse` (an agent operating the phone for the user fits no other type) with
 * a notification that says what the task does, opens the chat and offers Stop, and a partial wake
 * lock.
 *
 * The chat starts it ([start]) right after it hands a command to [Tasks]; it stops itself once
 * the task has no work, or a computer's task has taken the slot (or is being opened in it). A
 * [ACTION_STOP] start stops the
 * task's run ([TaskController.stop]) while the phone's task has work, and does nothing otherwise.
 * Should the system destroy it while it holds the phone's work (it saw that work and has not
 * stopped itself since), the run stops as a shutdown. An instance that stopped itself stops nothing
 * when it is destroyed, also when new work began meanwhile: that work is the next start's to keep
 * up. A computer's task that took the slot meanwhile is left alone: the instance stopped itself.
 *
 * While the phone's task (not a computer's) waits for a handoff, a second notification
 * ([HandoffNotice]) asks the user to do the step; its actions start this service with
 * [ACTION_HANDOFF_DONE] or [ACTION_HANDOFF_DECLINE], which answer that handoff only while the same
 * task still waits for it.
 *
 * The wake lock is renewed on every change of the task, each time for [WAKE_MS], longer than any
 * wait for the user ([LoopConfig] defaults), so it lapses only for a task that shows no change at
 * all for that long. The notification is posted again only when its text changes: the system drops
 * a package's notifications beyond a few a second, and a run writes records faster than that.
 */
class TaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock

    /** The text of the notification last posted, by [onStartCommand] or by [shown]. */
    private var posted: Int? = null

    private val handoffs = HandoffNotice(this)

    /**
     * Whether this instance holds the phone's work ([phonesWork]): it saw that work, and has
     * not stopped itself since. Once stopped it watches no more ([shown]); a later start of it
     * watches again.
     */
    private var holding = false

    override fun onCreate() {
        super.onCreate()
        val power = checkNotNull(getSystemService(PowerManager::class.java)) { "no PowerManager" }
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply { setReferenceCounted(false) }
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat
                .Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.task_channel))
                .build(),
        )
        createHandoffChannel(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val tasks = Tasks.of(this)
        // A stop from this service's notification is for the phone's work only: once a computer's
        // task holds the slot with nothing of the phone's queued, it would pause the computer.
        when (intent?.action) {
            ACTION_STOP -> if (tasks.view.value.phonesWork) tasks.stop()
            ACTION_HANDOFF_DONE -> answerHandoff(tasks, intent, UserReply.HandoffDone)
            ACTION_HANDOFF_DECLINE -> answerHandoff(tasks, intent, UserReply.Decline)
        }
        // Every start through startForegroundService must reach startForeground, even a stop.
        val view = tasks.view.value
        val text = textOf(view)
        ServiceCompat.startForeground(this, NotificationIds.TASK, notification(text), FOREGROUND_TYPE)
        posted = text
        if (watching == null) {
            // On the main thread the first change runs before launch returns: a task without work
            // ends the watch at once, and a watch that already ended is not kept.
            val watch =
                scope.launch {
                    try {
                        tasks.view.takeWhile(::shown).collect()
                    } finally {
                        watching = null
                    }
                }
            if (watch.isActive) watching = watch
        }
        return START_NOT_STICKY
    }

    /**
     * Answers with [reply] the handoff [intent] names, when the task waits for that very handoff:
     * the same task, the same prompt; else (an earlier task's or prompt's, another kind, none
     * valid) nothing.
     */
    private fun answerHandoff(
        tasks: TaskController,
        intent: Intent,
        reply: UserReply,
    ) {
        val named = handoffPromptOf(intent) ?: return
        val view = tasks.view.value
        val waiting = view.chat?.waitingFor as? PendingPrompt.Handoff
        if (view.task == named.task && waiting?.id == named.prompt) tasks.answer(named.prompt, reply)
    }

    /**
     * Shows [view] and says whether to keep following the task: once the phone's task has no work,
     * this instance stops itself and follows no more; the next work is the next start's to keep up,
     * also when that start reaches this instance.
     */
    private fun shown(view: TaskView): Boolean {
        // A computer's task's handoff is not the phone's to notify, also while a command of the
        // phone waits for that task to stop.
        val handoff = if (view.origin == TaskOrigin.CHAT) view.chat?.waitingFor as? PendingPrompt.Handoff else null
        handoffs.show(view.task, handoff)
        holding = view.phonesWork
        if (!view.phonesWork) {
            if (wakeLock.isHeld) wakeLock.release()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
        wakeLock.acquire(WAKE_MS)
        val text = textOf(view)
        if (text != posted) {
            val manager = NotificationManagerCompat.from(this)
            if (manager.areNotificationsEnabled()) {
                @Suppress("MissingPermission") // Checked just above; without it the service runs unseen.
                manager.notify(NotificationIds.TASK, notification(text))
                posted = text
            }
        }
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        handoffs.show(null, null)
        if (wakeLock.isHeld) wakeLock.release()
        if (holding) Tasks.of(this).stop(StopCause.SHUTDOWN)
        super.onDestroy()
    }

    private fun notification(
        @StringRes text: Int,
    ): Notification {
        val stop =
            PendingIntent.getService(
                this,
                0,
                Intent(this, TaskService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_task_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(text))
            .setContentIntent(openTaskIntent(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.task_stop), stop)
            .build()
    }

    companion object {
        /** Stops the task's run. */
        const val ACTION_STOP: String = "dev.phoneagent.action.STOP_TASK"

        /** Answers the handoff the task waits for, the prompt in the intent's data: the user did it. */
        const val ACTION_HANDOFF_DONE: String = "dev.phoneagent.action.HANDOFF_DONE"

        /** Answers the handoff the task waits for, the prompt in the intent's data: the user will not. */
        const val ACTION_HANDOFF_DECLINE: String = "dev.phoneagent.action.HANDOFF_DECLINE"

        private const val CHANNEL = "task"
        private const val WAKE_TAG = "PhoneAgent:task"
        private const val MARGIN_MS = 10 * 60_000L
        internal val WAKE_MS: Long =
            maxOf(
                LoopConfig.DEFAULT_CONFIRM_TIMEOUT_MS,
                LoopConfig.DEFAULT_QUESTION_TIMEOUT_MS,
                LoopConfig.DEFAULT_HANDOFF_TIMEOUT_MS,
            ) + MARGIN_MS

        private val FOREGROUND_TYPE =
            if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }

        /** Starts the service from a visible screen of the app (the only place a foreground service may start). */
        internal fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, TaskService::class.java))
        }

        /**
         * What the notification says while the task is [status]: what it waits for, or that it
         * works (also while it starts, and when it has no work left before the service stops).
         */
        internal fun textOf(status: TaskStatus): Int =
            when (status) {
                TaskStatus.WAITING_ANSWER -> R.string.task_waiting_user
                TaskStatus.WAITING_HANDOFF -> R.string.task_waiting_handoff
                TaskStatus.WAITING_UNLOCK -> R.string.task_waiting_lock
                TaskStatus.IDLE, TaskStatus.STARTING, TaskStatus.WORKING -> R.string.task_running
            }
    }
}

/** Opens the app on its existing activity stack from a task notification. */
internal fun openTaskIntent(context: Context): PendingIntent =
    PendingIntent.getActivity(
        context,
        0,
        Intent(
            context,
            MainActivity::class.java,
        ).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

/**
 * What the task notification says of [view]: that the model request is being retried, that a
 * card waits whose send cannot be checked, else what the task does ([TaskService.textOf]).
 */
@StringRes
private fun textOf(view: TaskView): Int =
    when {
        view.origin == TaskOrigin.CHAT && view.status == TaskStatus.WORKING && view.retryingModel -> {
            R.string.chat_model_retrying
        }

        view.status == TaskStatus.WAITING_ANSWER && asksUnverifiable(view) -> {
            R.string.task_waiting_unverifiable
        }

        else -> {
            TaskService.textOf(view.status)
        }
    }

/** Whether [view] waits on a card whose send the policy cannot check (`ConfirmCard.unverifiable`). */
private fun asksUnverifiable(view: TaskView): Boolean =
    view.chat
        ?.prompts
        .orEmpty()
        .values
        .any { it is PendingPrompt.Confirm && it.card.unverifiable }

/**
 * Whether the phone's own task has work: what [TaskService] runs for. A task the chat opened has
 * work as [TaskView.busy] says (its opening and its commands on the way included). Of a computer's
 * task, only a command the phone queued is the phone's work (the phone taking the slot back),
 * though the view still shows the computer's task: the opening of a task the computer started and
 * its command handed are the computer's, and a command of the phone's is handed only once the
 * computer's task has been left for a task of the chat's.
 */
private val TaskView.phonesWork: Boolean
    get() = (origin == TaskOrigin.CHAT && busy) || queued > 0
