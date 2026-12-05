package dev.phoneagent.core.model

import dev.phoneagent.core.ids.BlobRef

/**
 * Turns a [Credential] into the secret for a request. Injected into adapters when they are
 * built; implemented by the key store and the ChatGPT token source and wired by the app.
 * Secrets never appear in logs, exception messages or `toString`.
 *
 * Redaction (adapters, model-layer §2), for the secret a request used:
 * - Content the model produced is never rewritten. When the secret appears in any of it (text,
 *   tool call arguments, reasoning previews, opaque and signed blocks: Anthropic `thinking`,
 *   `redacted_thinking` and `tool_use`, Responses `reasoning` and `encrypted_content`, and the
 *   like), the whole reply fails as [ModelError.BadResponse] with a fixed text and
 *   [ModelError.discardsStreamed] set.
 * - Matching there is exact, on the secret and on its JSON-escaped form, with no fallback by
 *   shape, and every secret is matched whatever its length. A local service that needs no
 *   authentication uses [Credential.None], not a placeholder key.
 * - Diagnostic fields the server wrote (error bodies, refusal categories, metadata) are still
 *   rewritten to `***`, with a fallback by shape.
 */
public fun interface CredentialResolver {
    /**
     * The secret for [credential], or `null` for [Credential.None]. Throws [ModelError.Auth] or
     * [ModelError.SignInExpired] when no usable secret can be had.
     *
     * [rejected] is `null` for a first request. After a 401 it is the value that request sent. A
     * ChatGPT sign-in's tokens are sent unchanged (adapters refuse one they would have to change),
     * so for it [rejected] is byte for byte a value it handed out; an API key is sent without
     * surrounding whitespace. A resolver that renews values (a ChatGPT sign-in) hands out its
     * current value when that is not [rejected] (another request already renewed it), and renews
     * only when it is; a key store ignores it.
     *
     * A renewing resolver hands out only a value it still holds usable (not expired, its sign-in
     * not ended), never one it has replaced. Requests that wait on the same renewal share its one
     * outcome, value or failure, instead of renewing again.
     *
     * A [ModelError] this throws belongs to the call that gets it: the adapter may add the refused
     * request's diagnostic to it, so a resolver throws a new one each time, never a shared instance.
     */
    public suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue?
}

/**
 * A secret a [CredentialResolver] hands out or gets back: an API key or an access token. Its
 * `toString` shows no part of [value], so neither do logs, exception messages or data classes
 * that hold it. It is not serializable, and no public exception or diagnostic holds one.
 */
@JvmInline
public value class SecretValue(
    public val value: String,
) {
    override fun toString(): String = "SecretValue(***)"
}

/**
 * Reads the bytes of a [Part.Image] for an adapter, from the blob store of the session being
 * served. Injected into adapters when they are built.
 */
public fun interface BlobSource {
    /**
     * The bytes of [ref]. Throws `IOException` when the blob is missing or corrupted; the adapter
     * maps that to [ModelError.InvalidRequest].
     */
    public suspend fun bytes(ref: BlobRef): ByteArray
}
