package dev.phoneagent.app

import dev.phoneagent.core.protocol.ClientTasks

// Rejected: the app's root package is not app.server.
internal fun root(tasks: ClientTasks) = tasks
