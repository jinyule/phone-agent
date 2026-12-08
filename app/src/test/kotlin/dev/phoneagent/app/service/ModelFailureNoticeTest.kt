package dev.phoneagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.NotificationIds
import dev.phoneagent.app.task.ChatState
import dev.phoneagent.app.task.TaskOrigin
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.model.ModelErrorKind
import dev.phoneagent.core.session.AssistantAttempt
import dev.phoneagent.core.session.RequestRetry
import dev.phoneagent.core.session.SessionEvent
import dev.phoneagent.core.session.SessionRecord
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ModelFailureNoticeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val views = MutableStateFlow(TaskView(task = TaskId("phone-task"), chat = ChatState()))

    private fun shown(): Notification? = shadowOf(manager).getNotification(NotificationIds.MODEL_FAILURE)

    private fun record(vararg events: SessionEvent) {
        val chat = checkNotNull(views.value.chat)
        val folded =
            events.fold(chat) { state, event ->
                state.recorded(SessionRecord(state.lastSeq + 1, 0, event))
            }
        views.value = views.value.copy(chat = folded)
    }

    private fun failure(turn: Int) {
        record(
            TurnStarted(turn),
            AssistantAttempt(1, ModelErrorKind.AUTH, "provider error"),
            TurnEnded(turn, TurnEndReason.FAILED),
        )
    }

    @Test
    fun theChannelSaysItIsForFailedRequestsInEnglishToo() =
        runTest {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { ModelFailureNotice(context).watch(views) }
            failure(1)
            runCurrent()
            val channel = manager.getNotificationChannel(checkNotNull(shown()).channelId)
            assertEquals(
                listOf("Model request failures", "Shows when a failed model request ends a task turn."),
                listOf(channel.name.toString(), channel.description),
            )
        }

    @Test
    @Config(qualifiers = "zh-rCN")
    fun eachFailedTurnOfTheSameKindGetsOneLocalizedNotice() =
        runTest {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { ModelFailureNotice(context).watch(views) }
            failure(1)
            runCurrent()
            val first = shown()
            assertEquals("key 被拒绝。", first?.extras?.getString(Notification.EXTRA_TEXT))
            val channel = manager.getNotificationChannel(checkNotNull(first).channelId)
            assertEquals("模型请求失败", channel.name)
            assertEquals("模型请求失败而结束当前轮次时发出通知。", channel.description)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)

            views.value = views.value.copy(queued = 1)
            runCurrent()
            assertSame(first, shown())
            record(TurnStarted(2))
            runCurrent()
            assertNull(shown())
            record(AssistantAttempt(1, ModelErrorKind.AUTH, "provider error"), TurnEnded(2, TurnEndReason.FAILED))
            runCurrent()
            assertNotNull(shown())
            assertNotSame(first, shown())
        }

    @Test
    fun computerToolTasksAndTurnsThatDoNotEndOnAModelFailureDoNotNotify() =
        runTest {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { ModelFailureNotice(context).watch(views) }
            views.value = views.value.copy(origin = TaskOrigin.COMPUTER)
            failure(1)
            runCurrent()
            assertNull(shown())

            views.value = TaskView(task = TaskId("new-phone-task"), chat = ChatState())
            record(
                TurnStarted(1),
                AssistantAttempt(1, ModelErrorKind.NETWORK, "provider error"),
                RequestRetry(2, 0, ModelErrorKind.NETWORK),
                TurnEnded(1, TurnEndReason.STOPPED),
            )
            runCurrent()
            assertNull(shown())
            record(TurnStarted(2), TurnEnded(2, TurnEndReason.FAILED))
            runCurrent()
            assertNull(shown())
        }
}
