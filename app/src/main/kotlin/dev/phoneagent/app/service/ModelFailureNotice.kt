package dev.phoneagent.app.service

import android.content.Context
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.R
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.TurnFailure
import dev.phoneagent.app.ui.settings.kindText
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.flow.Flow

/** The dismissible notice for a failed turn, independent of either foreground service. */
internal class ModelFailureNotice(
    private val context: Context,
) {
    private val manager = NotificationManagerCompat.from(context)

    /** Posts a turn once and withdraws it when another turn or task takes its place. */
    suspend fun watch(views: Flow<TaskView>) {
        var last: Failure? = null
        var showing = false
        views.collect { view ->
            val next = failureOf(view)
            if (next == null && showing) {
                manager.cancel(NotificationIds.MODEL_FAILURE)
                showing = false
            } else if (next != null && next != last && manager.areNotificationsEnabled()) {
                post(next.turn)
                last = next
                showing = true
            }
        }
    }

    @Suppress("MissingPermission") // Checked by watch before posting.
    private fun post(turn: TurnFailure) {
        manager.createNotificationChannel(
            NotificationChannelCompat
                .Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(context.getString(R.string.model_failure_channel))
                .setDescription(context.getString(R.string.model_failure_channel_description))
                .build(),
        )
        val notice =
            NotificationCompat
                .Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_task_notification)
                .setContentTitle(context.getString(R.string.chat_model_failed))
                .setContentText(context.getString(kindText(turn.kind)))
                .setContentIntent(openTaskIntent(context))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(TIMEOUT_MS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
        manager.notify(NotificationIds.MODEL_FAILURE, notice)
    }

    private data class Failure(
        val task: TaskId,
        val turn: TurnFailure,
    )

    private companion object {
        const val CHANNEL = "model_failure"
        const val TIMEOUT_MS = 5 * 60_000L

        fun failureOf(view: TaskView): Failure? {
            val task = view.task
            val turn = view.chat?.turnFailure
            return if (view.origin != TaskOrigin.COMPUTER && task != null && turn != null) Failure(task, turn) else null
        }
    }
}
