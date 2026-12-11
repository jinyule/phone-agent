package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.SecretValue

// Allowed: the `model` contract and plan sign-in's own package.
abstract class Allowed(
    val credential: Credential,
    val refused: SecretValue?,
) : CredentialResolver

class PlanTokens(
    val allowed: Allowed,
)
