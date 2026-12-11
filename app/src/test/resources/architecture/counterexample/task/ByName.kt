package dev.phoneagent.app.task

// Rejected: a class loaded by name is a use too.
internal fun byName(): Class<*> = Class.forName("dev.phoneagent.core.protocol.ClientTasks")
