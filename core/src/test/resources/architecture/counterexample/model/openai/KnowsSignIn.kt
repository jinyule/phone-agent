package dev.phoneagent.core.model.openai

import dev.phoneagent.core.model.chatgpt.PlanTokens

// Rejected: the adapter gets a plan's token through the `model` contract, never from sign-in itself.
class KnowsSignIn(
    val tokens: PlanTokens,
)
