package dev.phoneagent.core.agent

import dev.phoneagent.core.protocol.McpOutcome

// Rejected: the loop must not know that a computer drives it; the protocol capability adapts to the loop.
fun isComputerCall(outcome: Any): Boolean = outcome is McpOutcome.Call
