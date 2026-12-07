package dev.phoneagent.app

/**
 * The id of every notification the app posts. None is posted with a tag, so two notifications that
 * shared an id would be one: posting either would replace the other, and withdrawing either would
 * withdraw both. Each id here is its own, and every place that posts, updates or withdraws a
 * notification names it from here.
 */
internal object NotificationIds {
    /** The phone's task's foreground notification (`TaskService`). */
    const val TASK: Int = 1

    /** The handoff the phone's task waits for (`HandoffNotice`). */
    const val HANDOFF: Int = 2

    /** The ask to pair the helper (`PairingNotifier`). */
    const val PAIRING: Int = 3

    /** The MCP server's foreground notification (`ToolServerService`). */
    const val TOOL_SERVER: Int = 4

    /** The model failure that ended a turn (`ModelFailureNotice`). */
    const val MODEL_FAILURE: Int = 5

    /** Every id above, in the order declared. */
    val all: List<Int> = listOf(TASK, HANDOFF, PAIRING, TOOL_SERVER, MODEL_FAILURE)
}
