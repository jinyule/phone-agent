package dev.phoneagent.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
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
import dev.phoneagent.core.ids.TaskId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/** What the chat screen can ask for. */
internal interface ChatActions {
    /**
     * The composer's [text]: the answer to the question the task waits for, else a command for the
     * task (a new one, the next one, or the start of the next run after a stop). Blank is ignored.
     */
    fun send(text: String)

    /**
     * Answers prompt [id] of [task] with [reply]: the task whose view showed the prompt, as prompt
     * ids count anew in each task. Nothing goes without a task.
     */
    fun answer(
        task: TaskId?,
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
 * back ([returns]); it waits in [scope], which outlives the view model (the process's, [Tasks]):
 * the answer is bound to its task and prompt, so a late one reaches nothing else.
 */
internal class ChatViewModel(
    private val tasks: TaskController,
    /** The apps an agent display may have left muted, by name, and whether this phone lets the helper mute apps. */
    val muted: Flow<MuteHint> = flowOf(MuteHint()),
    /** How the app gives the main display back; `null` (a test's): every answer goes at once. */
    private val returns: MainDisplayReturn? = null,
    /** Where an answer waits for [returns]; given with it. */
    private val scope: CoroutineScope? = null,
    private val startService: () -> Unit,
) : ViewModel(),
    ChatActions {
    /** The task as the chat shows it. */
    val view: StateFlow<TaskView> = tasks.view

    init {
        require(returns == null || scope != null) { "a way to give the display back needs a scope to wait in" }
    }

    /** The prompt whose answer waits for the app to leave the main display ([answer] with `leave`), if any. */
    private var leaving: Pair<ShownPrompt, Job>? = null

    override fun send(text: String) {
        if (text.isBlank()) return
        val shown = view.value
        val question = shown.chat?.waitingFor as? PendingPrompt.Ask
        if (question != null) {
            shown.task?.let { tasks.answer(it, question.id, UserReply.Answer(text.trim())) }
            return
        }
        tasks.send(text)
        startService()
    }

    override fun answer(
        task: TaskId?,
        id: PromptId,
        reply: UserReply,
    ) {
        if (task != null) tasks.answer(task, id, reply)
    }

    /**
     * Answers prompt [id] of [task] with [reply], as the user gave it in the app; nothing goes
     * without a task. An approval of the card, or the user's word that they did the handed-off step,
     * a task on the main display waits for lets the task act on the phone again, on the screen it
     * reads right after the answer: the app first leaves the display ([leave]: the activity moves
     * its task to the back, `false` when it did not move), and the answer goes once another app
     * settled on top, or [MainDisplayReturn]'s limit passed, to [task]'s prompt [id] only. The wait
     * runs in [scope], so it goes on once the activity stopped or was destroyed; it ends at once,
     * the answer not given, once the chat no longer shows [task] waiting for [id] (another task
     * took its place, the prompt was answered elsewhere or expired). While one such answer waits,
     * another tap on the same prompt does nothing; one on another prompt ends that wait. Any other
     * answer, and any answer of a task elsewhere, goes at once, the app left where it is.
     */
    fun answer(
        task: TaskId?,
        id: PromptId,
        reply: UserReply,
        leave: () -> Boolean,
    ) {
        if (task == null) return
        val prompt = ShownPrompt(task, id)
        val shown = view.value
        val waiting = shown.chat?.waitingFor?.takeIf { prompt.shownIn(shown) }
        val leaves = returns != null && shown.mainDisplay != null && waiting != null && letsAct(waiting, reply)
        if (leaves) leaveThenAnswer(prompt, reply, leave) else tasks.answer(task, id, reply)
    }

    /**
     * Starts the wait for [prompt]'s [reply] ([answerOnceBack]), unless one for it runs; one for
     * another prompt ends.
     */
    private fun leaveThenAnswer(
        prompt: ShownPrompt,
        reply: UserReply,
        leave: () -> Boolean,
    ) {
        val before = leaving?.takeIf { it.second.isActive }
        if (before?.first == prompt) return
        before?.second?.cancel()
        leaving = prompt to checkNotNull(scope).launch { answerOnceBack(prompt, reply, leave) }
    }

    /** Gives [reply] to [prompt] once the app left the main display, unless the chat stopped showing [prompt] first. */
    private suspend fun answerOnceBack(
        prompt: ShownPrompt,
        reply: UserReply,
        leave: () -> Boolean,
    ) {
        val stillShown =
            coroutineScope {
                val back = async { checkNotNull(returns).leave(leave) }
                val gone = async { view.first { !prompt.shownIn(it) } }
                select {
                    back.onAwait { true }
                    gone.onAwait { false }
                }.also { coroutineContext.cancelChildren() }
            }
        if (stillShown) tasks.answer(prompt.task, prompt.id, reply)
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
                    val scope = Tasks.scopeOf(app)
                    ChatViewModel(
                        Tasks.of(app),
                        mutedApps(AppSurfaces.of(app), AppNames(app)),
                        mainDisplayReturnIn(scope, app.packageName),
                        scope,
                    ) { TaskService.start(app) }
                }
            }
    }
}

/** Prompt [id] of [task]'s, as the chat showed it: prompt ids count anew in each task. */
internal data class ShownPrompt(
    val task: TaskId,
    val id: PromptId,
) {
    /** Whether [view] shows this task waiting for this prompt. */
    fun shownIn(view: TaskView): Boolean = view.task == task && view.chat?.waitingFor?.id == id
}

/** Whether [reply] to [prompt] lets the task act on the phone again: an approval of a card, a handoff done. */
private fun letsAct(
    prompt: PendingPrompt,
    reply: UserReply,
): Boolean =
    (prompt is PendingPrompt.Confirm && reply == UserReply.Approve) ||
        (prompt is PendingPrompt.Handoff && reply == UserReply.HandoffDone)
