package dev.phoneagent.core.adb

import dev.phoneagent.core.ids.TaskId

// Rejected: the one contract the adb client may use is `text`; any other, even layer 0, is not.
class UsesIds(
    val task: TaskId,
)
