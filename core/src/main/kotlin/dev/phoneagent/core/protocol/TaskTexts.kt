package dev.phoneagent.core.protocol

import dev.phoneagent.core.ids.TaskId

/**
 * The fixed texts a task-level call ([TaskTools]) is refused with. Model-visible: the
 * computer's model reads them. Each goes to the client only once its line is in the server's
 * audit file. Changes need the `prompt-surface/mcp/` goldens updated in the same change
 * (AGENTS.md §5).
 */
public data class TaskTexts(
    /** `task_run` while a task of the phone works. Says nothing of that task. */
    val busy: String = "手机上正在进行另一个任务，等它结束再试。",
    /** `task_run` while the computer's tool task lives; followed by its id, then [clientBusyEnd]. */
    val clientBusy: String = "电脑的工具调用任务还在进行（",
    /** Closes [clientBusy]. */
    val clientBusyEnd: String = "），先 task_cancel 它。",
    /** A task id the computer may not follow: unknown, the phone's own task, or one left behind. */
    val noTask: String = "没有这个任务。",
    /** Arguments that do not fit the tool's `inputSchema`. */
    val invalidArgs: String = "参数不符合这个工具的 inputSchema，请按 tools/list 里的定义重新调用。",
    /** `task_run` while the phone has no main model set up. */
    val noModel: String = "手机上还没有设置好主模型，任务没有开始。请手机上的用户先设置模型。",
    /** `task_run` while the main model's key must be entered again. */
    val keyMissing: String = "手机上的主模型需要重新输入 API key，任务没有开始。请手机上的用户先处理。",
    /** `task_run` while the main model needs the user to sign in on the phone. */
    val signInNeeded: String = "手机上的主模型需要用户在手机上登录，任务没有开始。请手机上的用户先登录。",
    /** `task_run` when the task's log could not be created. */
    val storage: String = "手机上无法创建任务的记录，任务没有开始。",
    /** `task_run` that failed otherwise. */
    val unexpected: String = "手机上开始任务时出错了，任务没有开始。",
) {
    /** The refusal of `task_run` while the computer's tool task [taskId] lives. */
    public fun clientBusyFor(taskId: TaskId): String = clientBusy + taskId.value + clientBusyEnd
}
