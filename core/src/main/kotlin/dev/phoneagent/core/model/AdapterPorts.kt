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
public interface CredentialResolver {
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

    /**
     * [value], which this handed out for [credential], is refused for good: a ChatGPT plan request
     * sent it and got a 401 that a fresh token should have fixed, and either
     * - that was after the request's one fresh token (the request ends with that 401's error), or
     * - the renewal ([secret] with [value] as `rejected`) handed back no token the request can
     *   send: nothing, [value] itself, or a value the adapter would have to change to send it
     *   (empty, or holding anything but printable ASCII without spaces). Then nothing more is sent,
     *   the request ends as [ModelError.SignInExpired] with the first 401's diagnostic, and the
     *   value handed back is not passed here.
     *
     * A renewing resolver does not hand [value] out again (it renews first, unless it has already
     * replaced it); a key store ignores it.
     *
     * It is called once per request, with the last value the request sent, and for nothing else:
     * not for the first 401 (that one asks for a fresh token through [secret]), a [ModelError] the
     * renewal throws (that error ends the request as it is, with the first 401's diagnostic when it
     * has none), a refusal a new token cannot fix (a grant that does not authorize the request), a
     * network or server failure, a rate limit, or an API key. It does not throw: the request ends
     * with its own error.
     */
    public suspend fun refused(
        credential: Credential,
        value: SecretValue,
    )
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
