package dev.phoneagent.app.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.phoneagent.app.MainActivity
import dev.phoneagent.app.R
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.ui.chat.kindText
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ports.HandoffKind

/** The channel of the notifications that ask the user to do a step on the phone (a handoff). */
internal const val HANDOFF_CHANNEL: String = "handoff"

private const val HANDOFF_NOTIFICATION_ID = 2
private const val PROMPT_SCHEME = "phoneagent-prompt"
private const val TAG = "PhoneAgentHandoff"

/**
 * Creates [HANDOFF_CHANNEL], of high importance so that the notification may show on top of what
 * the user does; the user may change it later, which this leaves alone.
 */
internal fun createHandoffChannel(context: Context) {
    NotificationManagerCompat.from(context).createNotificationChannel(
        NotificationChannelCompat
            .Builder(HANDOFF_CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH)
            .setName(context.getString(R.string.handoff_channel))
            .build(),
    )
}

/** Prompt [prompt] of task [task]: prompt ids count anew in each task, so a prompt is named by both. */
internal data class TaskPrompt(
    val task: TaskId,
    val prompt: PromptId,
)

/**
 * The prompt an intent of a handoff notification's action answers, from its data: the prompt in
 * its scheme-specific part, the task in its fragment; `null` when the data does not name both, each
 * a valid id. A boundary: the intent comes back through the system.
 */
internal fun handoffPromptOf(intent: Intent): TaskPrompt? {
    val data = intent.data?.takeIf { it.scheme == PROMPT_SCHEME } ?: return null
    return try {
        TaskPrompt(TaskId(data.fragment.orEmpty()), PromptId(data.schemeSpecificPart.orEmpty()))
    } catch (invalid: IllegalArgumentException) {
        Log.w(TAG, "a handoff action named no valid task and prompt", invalid)
        null
    }
}

/**
 * The notification of the handoff the task waits for, on [HANDOFF_CHANNEL]: it says what to do by
 * the handoff's kind only, never in the model's words, and shows none of it on a locked screen. Its
 * two actions start [TaskService] with [TaskService.ACTION_HANDOFF_DONE] or
 * [TaskService.ACTION_HANDOFF_DECLINE] for that task's prompt ([TaskPrompt]), which is in the
 * intent's data so that each prompt of each task has intents of its own. Posted when the handoff
 * starts, again only for another prompt, withdrawn once it ends. The first [show] also withdraws a
 * notification an earlier process left (the system keeps it after the process went): only then
 * is what is posted not known. Called on one thread.
 */
internal class HandoffNotice(
    private val context: Context,
) {
    private var posted: Posted? = null

    /** Whether [show] was called: from then on [posted] is what the system shows. */
    private var shown = false

    /**
     * Shows [handoff], the prompt task [task] waits for, or withdraws the notification when either
     * is `null`.
     */
    fun show(
        task: TaskId?,
        handoff: PendingPrompt.Handoff?,
    ) {
        val next = if (task != null && handoff != null) Posted(TaskPrompt(task, handoff.id), handoff.kind) else null
        if (shown && next == posted) return
        shown = true
        val manager = NotificationManagerCompat.from(context)
        if (next == null) {
            manager.cancel(HANDOFF_NOTIFICATION_ID)
            posted = null
        } else if (manager.areNotificationsEnabled()) {
            @Suppress("MissingPermission") // Checked just above; without it the chat still asks.
            manager.notify(HANDOFF_NOTIFICATION_ID, notification(next))
            posted = next
        }
    }

    private fun notification(handoff: Posted): Notification {
        val open =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val done = context.getString(R.string.handoff_did_it)
        return NotificationCompat
            .Builder(context, HANDOFF_CHANNEL)
            .setSmallIcon(R.drawable.ic_task_notification)
            .setContentTitle(context.getString(kindText(handoff.kind)))
            .setContentText(context.getString(R.string.handoff_notice_text, done))
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, done, answer(TaskService.ACTION_HANDOFF_DONE, handoff.prompt))
            .addAction(
                0,
                context.getString(R.string.handoff_give_back),
                answer(TaskService.ACTION_HANDOFF_DECLINE, handoff.prompt),
            ).build()
    }

    private fun answer(
        action: String,
        named: TaskPrompt,
    ): PendingIntent =
        PendingIntent.getService(
            context,
            0,
            Intent(
                context,
                TaskService::class.java,
            ).setAction(action).setData(Uri.fromParts(PROMPT_SCHEME, named.prompt.value, named.task.value)),
            PendingIntent.FLAG_IMMUTABLE,
        )
}

/** The handoff notification shown: for [prompt], a handoff of [kind]. */
private data class Posted(
    val prompt: TaskPrompt,
    val kind: HandoffKind,
)
