package dev.phoneagent.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.phoneagent.app.adapters.surface.AppSurfaces
import dev.phoneagent.app.service.TaskService
import dev.phoneagent.app.task.PendingPrompt
import dev.phoneagent.app.task.StartOption
import dev.phoneagent.app.task.TaskController
import dev.phoneagent.app.task.TaskView
import dev.phoneagent.app.task.Tasks
import dev.phoneagent.core.agent.UserReply
import dev.phoneagent.core.ids.PromptId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** What the chat screen can ask for. */
internal interface ChatActions {
    /**
     * The composer's [text]: the answer to the question the task waits for, else a command for the
     * task (a new one, the next one, or the start of the next run after a stop). Blank is ignored.
     */
    fun send(text: String)

    /** Answers prompt [id] with [reply]. */
    fun answer(
        id: PromptId,
        reply: UserReply,
    )

    /** Answers question [id] before the task starts with [option]. */
    fun answerStart(
        id: Long,
        option: StartOption,
    )

    /** Stops the task's run, or ends its start while a question before it waits. */
    fun stop()

    /** Starts over with an empty chat (only when the task has no work). */
    fun newTask()

    /**
     * Takes the commands given back to the composer (`TaskView.unsent`, oldest first), once: the
     * run before still wrote the task's log when they were sent, or their start was cancelled.
     */
    fun takeUnsent(): List<String>
}

/**
 * The chat screen's state: the process's task ([Tasks]), which outlives the screen. A command
 * starts [TaskService] first ([startService]), from the visible screen, the only place it may
 * start, so the task keeps the CPU up and has its notification while it works.
 *
 * An answer that lets a task on the main display act again waits until the app gave the display
 * back ([returns]); it waits in [scope], the view model's own unless a test gives one.
 */
internal class ChatViewModel(
    private val tasks: TaskController,
    /** The apps an agent display may have left muted, by name, and whether this phone lets the helper mute apps. */
    val muted: Flow<MuteHint> = flowOf(MuteHint()),
    /** How the app gives the main display back; `null` (a test's): every answer goes at once. */
    private val returns: MainDisplayReturn? = null,
    private val scope: CoroutineScope? = null,
    private val startService: () -> Unit,
) : ViewModel(),
    ChatActions {
    /** The task as the chat shows it. */
    val view: StateFlow<TaskView> = tasks.view

    /** The answer waiting for the app to leave the main display ([answer] with `leave`), if any. */
    private var leaving: Job? = null

    override fun send(text: String) {
        if (text.isBlank()) return
        val question = view.value.chat?.waitingFor as? PendingPrompt.Ask
        if (question != null) {
            tasks.answer(question.id, UserReply.Answer(text.trim()))
            return
        }
        tasks.send(text)
        startService()
    }

    override fun answer(
        id: PromptId,
        reply: UserReply,
    ) {
        tasks.answer(id, reply)
    }

    /**
     * Answers prompt [id] with [reply], as the user gave it in the app. An approval of the card, or
     * the user's word that they did the handed-off step, a task on the main display waits for lets
     * the task act on the phone again, on the screen it reads right after the answer: the app first
     * leaves the display ([leave]: the activity moves
     * its task to the back, `false` when it did not move), and the answer goes once another app
     * settled on top, or [MainDisplayReturn]'s limit passed. The wait runs in the view model's
     * scope, so it goes on once the activity stopped; should the view model be cleared meanwhile,
     * the answer does not go, and the prompt expires. While one such answer waits, another tap does
     * nothing. Any other answer, and any answer of a task elsewhere, goes at once, the app left
     * where it is.
     */
    fun answer(
        id: PromptId,
        reply: UserReply,
        leave: () -> Boolean,
    ) {
        val shown = view.value
        val waiting = shown.chat?.waitingFor
        val leaves = returns != null && shown.mainDisplay != null && waiting?.id == id && letsAct(waiting, reply)
        if (!leaves) {
            tasks.answer(id, reply)
            return
        }
        if (leaving?.isActive == true) return
        leaving =
            (scope ?: viewModelScope).launch {
                checkNotNull(returns).leave(leave)
                tasks.answer(id, reply)
            }
    }

    override fun answerStart(
        id: Long,
        option: StartOption,
    ) {
        tasks.answerStart(id, option)
    }

    override fun stop() {
        tasks.stop()
    }

    override fun newTask() {
        tasks.newTask()
    }

    override fun takeUnsent(): List<String> = tasks.takeUnsent()

    companion object {
        /** Builds the view model on the process's task and the app's agent displays. */
        val Factory: ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    val app = checkNotNull(this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY])
                    ChatViewModel(
                        Tasks.of(app),
                        mutedApps(AppSurfaces.of(app), AppNames(app)),
                        MainDisplayReturn(app.packageName),
                    ) { TaskService.start(app) }
                }
            }
    }
}

/** Whether [reply] to [prompt] lets the task act on the phone again: an approval of a card, a handoff done. */
private fun letsAct(
    prompt: PendingPrompt,
    reply: UserReply,
): Boolean =
    (prompt is PendingPrompt.Confirm && reply == UserReply.Approve) ||
        (prompt is PendingPrompt.Handoff && reply == UserReply.HandoffDone)
