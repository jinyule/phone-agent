package dev.phoneagent.app.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.R
import dev.phoneagent.app.task.FakeTask
import dev.phoneagent.app.task.TASK
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.app.task.command
import dev.phoneagent.core.agent.Phase
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.agent.WaitReason
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.ids.PromptId
import dev.phoneagent.core.ids.ProviderId
import dev.phoneagent.core.ids.TaskId
import dev.phoneagent.core.ids.ToolCallId
import dev.phoneagent.core.model.Part
import dev.phoneagent.core.model.StopReason
import dev.phoneagent.core.ports.ConfirmCard
import dev.phoneagent.core.ports.ConfirmReason
import dev.phoneagent.core.ports.HandoffKind
import dev.phoneagent.core.session.ApprovalAsked
import dev.phoneagent.core.session.AssistantMessage
import dev.phoneagent.core.session.HandoffStarted
import dev.phoneagent.core.session.StopCause
import dev.phoneagent.core.session.TurnEndReason
import dev.phoneagent.core.session.TurnEnded
import dev.phoneagent.core.session.TurnStarted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

/**
 * The notification of a handoff the task waits for: on a channel of its own that may interrupt,
 * saying what to do by the handoff's kind only, hidden on a locked screen, answered from its two
 * actions, and gone once the handoff ends.
 */
@RunWith(AndroidJUnit4::class)
class HandoffNoticeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val task = FakeTask()

    /** The task after [task], once the user starts a new one; its prompts count from 1 again. */
    private val later = FakeTask(id = TaskId("task-2"))
    private val launched = ArrayDeque(listOf(task, later))
    private val tasks =
        TaskController(
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        ) { _, _ -> launched.removeFirst().started }
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val first = PromptId("prompt-1")
    private val second = PromptId("prompt-2")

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

    /** The service of a task with work, its turn open: [on], the task the command [text] goes to. */
    private fun working(
        on: FakeTask = task,
        text: String = "a",
    ): ServiceController<TaskService> {
        tasks.send(text)
        idle()
        on.append(TurnStarted(1))
        on.append(command(text))
        return started()
    }

    private fun waitForHandoff(
        id: PromptId,
        kind: HandoffKind = HandoffKind.LOGIN,
        on: FakeTask = task,
    ) {
        on.append(HandoffStarted(id, kind, "$MARKER log in to the mail", ToolCallId("call-$id")))
        on.run.phase.value = Phase.Waiting(WaitReason.HANDOFF, id)
        idle()
    }

    private fun handoffShown(): Notification? =
        shadowOf(manager).allNotifications.singleOrNull {
            it.channelId ==
                HANDOFF_CHANNEL
        }

    private fun Notification.title(): String? = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    private fun Notification.text(): String? = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** The intent [action]'s button of [notice] sends. */
    private fun Notification.intentOf(action: Int): Intent = shadowOf(actions[action].actionIntent).savedIntent

    @Test
    fun aHandoffIsPostedOnItsOwnChannelByItsKindOnlyAndHiddenWhenLocked() {
        working()

        waitForHandoff(first, HandoffKind.PAYMENT)

        val channel = manager.getNotificationChannel(HANDOFF_CHANNEL)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel?.importance)
        val notice = checkNotNull(handoffShown()) { "no handoff notification" }
        assertEquals(context.getString(R.string.handoff_kind_payment), notice.title())
        assertEquals(
            context.getString(R.string.handoff_notice_text, context.getString(R.string.handoff_did_it)),
            notice.text(),
        )
        assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
        assertEquals(
            listOf(context.getString(R.string.handoff_did_it), context.getString(R.string.handoff_give_back)),
            notice.actions.map { it.title.toString() },
        )
        val texts =
            listOf(
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_BIG_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_INFO_TEXT,
                Notification.EXTRA_SUMMARY_TEXT,
            )
        val shown = texts.map { "${notice.extras.getCharSequence(it)}" } + "${notice.tickerText}"
        assertEquals("the model's words are not shown", emptyList<String>(), shown.filter { MARKER in it })
    }

    @Test
    fun itsActionsAnswerTheHandoffDoneOrDeclined() {
        working()
        waitForHandoff(first)
        val notice = checkNotNull(handoffShown())

        started(notice.intentOf(0))
        started(notice.intentOf(1))

        assertEquals(listOf(first to UserReply.HandoffDone, first to UserReply.Decline), task.run.answers)
    }

    @Test
    fun anActionOfAnEarlierHandoffOrOfAnotherKindOfPromptAnswersNothing() {
        working()
        waitForHandoff(first)
        val old = checkNotNull(handoffShown())
        task.run.phase.value = Phase.Running(1, 2)
        idle()
        waitForHandoff(second)

        started(old.intentOf(0))
        val card = ConfirmCard(ToolCallId("call-9"), ConfirmReason.SPEND, "pay")
        task.append(ApprovalAsked(first, card, 100))
        task.run.phase.value = Phase.Waiting(WaitReason.USER, first)
        idle()
        started(old.intentOf(1))

        assertEquals(emptyList<Pair<PromptId, UserReply>>(), task.run.answers)
    }

    @Test
    fun anActionOfTheTaskBeforeAnswersNothingInTheNextOneEvenForAHandoffOfTheSameId() {
        val service = working()
        waitForHandoff(first)
        val old = checkNotNull(handoffShown())
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()
        service.destroy()
        tasks.newTask()
        idle()
        task.run.phase.value = Phase.Stopped(StopCause.USER)
        idle()

        working(later, "b")
        waitForHandoff(first, on = later)
        val current = checkNotNull(handoffShown())
        started(old.intentOf(0))
        started(current.intentOf(1))

        assertEquals("only the next task's own action", listOf(first to UserReply.Decline), later.run.answers)
        assertEquals(emptyList<Pair<PromptId, UserReply>>(), task.run.answers)
    }

    @Test
    fun anActionWhoseDataNamesNoValidTaskAndPromptAnswersNothing() {
        working()
        waitForHandoff(first)
        val done = checkNotNull(handoffShown()).intentOf(0)
        val scheme = checkNotNull(done.data?.scheme)
        val own = TASK.value
        val long = "x".repeat(LONG_ID)

        started(Intent(done).setData(null))
        started(Intent(done).setData(Uri.fromParts("other", first.value, own)))
        val wrong =
            listOf(
                " " to own,
                "prompt-1$BELL" to own,
                long to own,
                first.value to null,
                first.value to " ",
                first.value to "task-1$BELL",
                first.value to long,
            )
        for ((prompt, named) in wrong) started(Intent(done).setData(Uri.fromParts(scheme, prompt, named)))
        val answeredByThem = task.run.answers.toList()
        started(done)

        assertEquals(emptyList<Pair<PromptId, UserReply>>(), answeredByThem)
        assertEquals("the notification's own action", listOf(first to UserReply.HandoffDone), task.run.answers)
    }

    @Test
    fun theHandoffIsPostedOnceAndWithdrawnWhenItEndsOrTheTaskHasNoWork() {
        working()
        waitForHandoff(first)
        val posted = shadowOf(manager).allNotifications.filter { it.channelId == HANDOFF_CHANNEL }
        task.append(
            AssistantMessage(1, ProviderId("p"), ModelId("m"), listOf(Part.Text("waiting")), StopReason.END_TURN),
        )
        idle()
        val stillOne = handoffShown()

        task.run.phase.value = Phase.Running(1, 2)
        idle()
        val afterItEnded = handoffShown()
        waitForHandoff(second)
        val again = handoffShown()
        task.append(TurnEnded(1, TurnEndReason.COMPLETED))
        task.run.phase.value = Phase.Done
        idle()

        assertEquals(1, posted.size)
        assertTrue("not posted again for a record", stillOne === posted.single())
        assertNull(afterItEnded)
        assertEquals(context.getString(R.string.handoff_kind_login), again?.title())
        assertNull("no work: withdrawn", handoffShown())
        assertFalse(tasks.view.value.busy)
    }

    @Test
    fun aServiceDestroyedWithAHandoffShownWithdrawsIt() {
        val service = working()
        waitForHandoff(first)
        val shown = handoffShown()

        service.destroy()

        assertTrue(shown != null)
        assertNull(handoffShown())
    }

    @Test
    fun aServiceStartedAnewWithdrawsAHandoffLeftFromBeforeAndStillPostsTheCurrentOne() {
        val original = working()
        waitForHandoff(first)
        val oldAction = checkNotNull(handoffShown()).intentOf(0)
        // The process went without the service's onDestroy; the system kept the notification. The
        // new process has a controller of its own, with no task yet.
        val fresh =
            TaskController(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) { _, _ -> later.started }
        Tasks.install(context, fresh)
        try {
            val recreated = started(oldAction)
            val afterStart = handoffShown()
            fresh.send("b")
            // As the chat does after each command; the instance stopped itself, having seen no work.
            recreated.startCommand(0, 2)
            idle()
            later.append(TurnStarted(1))
            later.append(command("b"))
            waitForHandoff(first, on = later)
            val current = handoffShown()
            recreated.destroy()

            assertNull("withdrawn as the new service first follows the task", afterStart)
            assertEquals(emptyList<Pair<PromptId, UserReply>>(), task.run.answers)
            assertEquals(emptyList<Pair<PromptId, UserReply>>(), later.run.answers)
            assertEquals(TaskPrompt(later.run.id, first), current?.let { handoffPromptOf(it.intentOf(0)) })
        } finally {
            original.destroy()
        }
    }

    private companion object {
        const val MARKER = "MODEL-WORDS-7f3a"
        const val BELL = '\u0007'
        const val LONG_ID = 300
    }
}
