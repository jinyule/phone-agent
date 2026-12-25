package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.SecretValue

/**
 * Every credential a saved provider can have, each from the one store that holds its kind: an API
 * key from [keys], a ChatGPT plan's token from [signIns]. A ref names an entry of its kind's store
 * only, so a key is never looked up among the sign-ins nor a sign-in among the keys, not even when
 * both have the same ref. A refusal goes to the store that handed the value out.
 *
 * Requests that need no sign-in never build the sign-in code.
 */
internal class AppCredentials(
    private val keys: CredentialResolver,
    private val signIns: ChatGptSignIns,
) : CredentialResolver {
    override suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue? =
        when (credential) {
            Credential.None -> null
            is Credential.ApiKey -> keys.secret(credential, rejected)
            is Credential.ChatGptPlan -> signIns.sessions().secret(credential.sessionRef, rejected)
        }

    override suspend fun refused(
        credential: Credential,
        value: SecretValue,
    ): Unit =
        when (credential) {
            Credential.None -> Unit
            is Credential.ApiKey -> keys.refused(credential, value)
            is Credential.ChatGptPlan -> signIns.sessions().refused(credential.sessionRef, value)
        }
}
