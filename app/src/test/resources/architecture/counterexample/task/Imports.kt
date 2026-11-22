package dev.phoneagent.app.task

import dev.phoneagent.core.protocol.ClientTasks

// Rejected: app.task reaches the computer's tasks through its own interface, not ClientTasks.
internal fun imports(tasks: ClientTasks) = tasks
