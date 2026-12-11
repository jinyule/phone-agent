package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import java.io.IOException

/**
 * Where sign-in records are kept, one per session ref: encrypted by the app, apart from API
 * keys. Calls for one ref never overlap ([ChatGptSessions] holds its lock around them).
 */
public interface ChatGptVault {
    /**
     * The record under [ref], or `null` when there is none. Throws [VaultUnavailable] when it
     * cannot be read now but may be later, [VaultLost] when it never can be, and any other
     * [IOException] counts as [VaultUnavailable].
     */
    public suspend fun read(ref: SecretRef): ByteArray?

    /**
     * Replaces the record under [ref] whole, or leaves it as it was and throws [IOException]. A
     * record is never more than [MAX_SESSION_RECORD_BYTES]; a vault must take one that size.
     */
    public suspend fun write(
        ref: SecretRef,
        record: ByteArray,
    )

    /** Removes the record under [ref]; nothing when there is none. Throws [IOException] when it stays. */
    public suspend fun delete(ref: SecretRef)
}

/** The most bytes a sign-in record [ChatGptVault.write] is given may have. */
public const val MAX_SESSION_RECORD_BYTES: Int = 64 * 1024

/** A record that cannot be read now (the key store is busy or locked); the file stays. */
public class VaultUnavailable(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** A record that can never be read again (its key is gone, or its bytes fail authentication). */
public class VaultLost(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Where this install's host id ([HostId]) is kept: written once, when there is none. */
public interface HostIdStore {
    /** The saved host id as written, or `null` when none was saved. Throws [IOException] when it cannot be read. */
    public suspend fun read(): String?

    /** Saves [value]. Throws [IOException] when it could not be saved. */
    public suspend fun write(value: String)
}

/** Wall-clock time in Unix milliseconds: token lifetimes and ID token times are on it. */
public fun interface WallClock {
    /** Now, in Unix milliseconds. */
    public fun nowMs(): Long
}
