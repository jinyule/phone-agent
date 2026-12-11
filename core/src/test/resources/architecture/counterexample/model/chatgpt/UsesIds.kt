package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.ids.TaskId

// Rejected: the one contract plan sign-in may use is `model`; any other, even layer 0, is not.
class UsesIds(
    val task: TaskId,
)
