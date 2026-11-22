package dev.phoneagent.app.server

import dev.phoneagent.core.protocol.ClientTasks

// Allowed: app.server is where the protocol is used.
internal fun allowed(tasks: ClientTasks) = tasks
