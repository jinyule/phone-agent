package dev.phoneagent.core.assembly

import dev.phoneagent.core.model.chatgpt.PlanTokens

// Rejected: plan sign-in is wired by the app; the assembly, and the tools it wires, never reach it.
class SignsIn(
    val tokens: PlanTokens,
)
