package dev.phoneagent.core.text

import dev.phoneagent.core.ids.TaskId

// Rejected: `text` uses no other package, not even one of its own layer, so the adb client can use it.
class UsesIds(
    val task: TaskId,
)
