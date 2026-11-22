package dev.phoneagent.core.protocol

import dev.phoneagent.core.agent.WaitReason

/**
 * The fixed texts of a task an MCP client drives (D8, D9, D10). Model-visible: [opened],
 * [continued] and [idleEnd] go into the task's log as its user messages and final answer;
 * [queueFull], [paused], [notRun] and [busy] are what the client's model reads for a call the phone
 * did not run; the `waiting` ones are the progress messages of a call waiting on the phone. Changes
 * need the `prompt-surface/mcp/` goldens updated in the same change (AGENTS.md §5).
 */
public data class ClientTexts(
    /**
     * Opens the task's first turn; followed by the client's name, then [openedEnd]. The name is the
     * one the client gave itself (`clientInfo`), unchecked, so the text says it is the client's own.
     */
    val opened: String = "电脑通过 MCP 直接调用手机工具（客户端自称：",
    /** Closes [opened]. */
    val openedEnd: String = "）。",
    /** Stands for the client's name when it gave none. */
    val unnamed: String = "未说明",
    /** Opens every later turn of the task: after a stopped call, or after a turn ended otherwise. */
    val continued: String = "电脑继续调用工具。",
    /** The final answer of a task whose client stopped calling for a while; it ends the task. */
    val idleEnd: String = "电脑停止了调用。",
    /** A call that found the queue full. */
    val queueFull: String = "前面的调用还没结束，请等它们返回后再调用。",
    /** A call while the user on the phone has stopped the computer's calls. */
    val paused: String = "用户在手机上停止了电脑的操作，请在手机上点“允许电脑继续”。",
    /** A queued call whose task ended before it ran (a limit, a failure, the server closing). */
    val notRun: String = "未执行：电脑的这个任务已经结束。如果仍然需要，请重新调用。",
    /** A call that would open a task while the phone's one task slot is taken by a task of its own. */
    val busy: String = "手机上正在进行另一个任务，等它结束再调用。",
    /** The progress message while a call waits for the user to confirm (or answer) on the phone. */
    val waitingUser: String = "等待手机上的用户确认",
    /** The progress message while a call waits for the user to finish a handed-off step. */
    val waitingHandoff: String = "等待手机上的用户接手",
    /** The progress message while a call waits for the phone to be unlocked. */
    val waitingUnlock: String = "等待手机解锁",
) {
    /** The progress message while a call waits for [reason]: fixed, never what the phone shows. */
    public fun waiting(reason: WaitReason): String =
        when (reason) {
            WaitReason.USER -> waitingUser
            WaitReason.HANDOFF -> waitingHandoff
            WaitReason.LOCK -> waitingUnlock
        }

    /** The first user message of a task for the client named [client] (`null`: it gave no name). */
    public fun openedFor(client: String?): String = opened + (client?.takeIf { it.isNotEmpty() } ?: unnamed) + openedEnd
}
