package dev.phoneagent.core.protocol.http

import dev.phoneagent.core.agent.TaskRuntime
import dev.phoneagent.core.protocol.McpDispatcher
import dev.phoneagent.core.session.SessionStore
import dev.phoneagent.core.tool.Tool

// Allowed: contracts up to the agent, and the capability's own packages.
abstract class Allowed(
    val dispatcher: McpDispatcher,
    val runtime: TaskRuntime,
    val store: SessionStore,
    val tools: List<Tool>,
)
