package dev.phoneagent.app.signin

import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.KeptSignIn
import dev.phoneagent.core.model.SecretRef

/**
 * The ChatGPT sign-ins a device test makes with [services]. It runs only where the user has none
 * ([requireNone]) and deletes only what came after that ([deleteOwn]): deleting one of the user's here
 * would tell the test's server, and ChatGPT would keep the connection.
 */
internal class OwnSignIns(
    private val services: ModelServices,
) {
    /** The sign-ins that were there before the test; `null` until [requireNone] looked. */
    private var others: Set<SecretRef>? = null

    /** The sign-ins on this phone. */
    suspend fun kept(): List<KeptSignIn> =
        checkNotNull(services.chatGptSignIns.kept()) { "the sign-ins on this phone cannot be read" }

    /** Fails when this phone has a sign-in, before the test makes any. */
    suspend fun requireNone() {
        val there = kept().map { it.ref }.toSet()
        others = there
        if (there.isNotEmpty()) {
            throw AssertionError(
                "${there.size} ChatGPT sign-in(s) on this phone: delete them in the app's settings first",
            )
        }
    }

    /** Deletes the sign-ins made since [requireNone]; none before it looked. */
    suspend fun deleteOwn() {
        val before = others ?: return
        for (signIn in kept()) if (signIn.ref !in before) services.endSignIn(signIn.ref, delete = true)
    }
}
