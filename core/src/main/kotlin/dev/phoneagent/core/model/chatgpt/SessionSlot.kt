package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import java.io.IOException
import kotlin.time.ComparableTimeMark

/** A record as [SessionSlot] sees it: [Present], or [Failed] to be had. */
internal sealed interface View {
    class Present(
        val record: SessionRecord,
    ) : View

    class Failed(
        val failure: Failure.Fixed,
    ) : View
}

/**
 * What one renewal came to, shared by everyone waiting on it. A token in it expires at
 * `expiresAtMs` on the wall clock, which a waiter that resumes late checks again.
 */
internal sealed interface Outcome {
    class Issued(
        val value: SecretValue,
        val expiresAtMs: Long,
    ) : Outcome

    class Failed(
        val failure: Failure,
    ) : Outcome

    /**
     * The tokens were kept and the renewal came to [failure]: [value] is the current token when it
     * may still go out, to any caller but one that had it [rejected][TokenIssuer.issued]. No
     * renewal starts before [until] (the [Pause]); a caller that gets no token is told what is
     * left till then.
     */
    class Kept(
        val value: SecretValue?,
        val expiresAtMs: Long,
        val failure: Failure,
        val until: ComparableTimeMark,
    ) : Outcome
}

/**
 * After a renewal of [token] that kept the tokens: no renewal of it starts before [until], and
 * what is due meanwhile comes to [failure] (or the token itself, as [Outcome.Kept]).
 */
internal class Pause(
    val token: String,
    val until: ComparableTimeMark,
    val failure: Failure,
)

/**
 * The in-process state of one session ref. [state] guards everything here and every vault
 * call for the ref, but for the renewal's own writes while [renewal] is set: then nothing else
 * touches the vault. [operations] serializes sign-in commits, sign-outs and deletions.
 *
 * [cached] is the record last read or written, `null` to read it again. [unsaved] is a record this
 * process trusts that is not on disk yet (a renewal or ending whose write failed); it is written
 * before anything is handed out, and it is what a sign-out starts from.
 */
internal class SessionSlot(
    val ref: SecretRef,
    private val vault: ChatGptVault,
) {
    val state = Mutex()
    val operations = Mutex()
    var cached: SessionRecord? = null
    private var unsaved: SessionRecord? = null
    var renewal: Deferred<Outcome>? = null

    /**
     * The access token a plan request last sent before it ended with a 401
     * ([ChatGptSessions.refused]), set only while it was the [cached] one: while it is the current
     * one, it does not go out, and the next hand-out renews first. A renewal that brings new
     * tokens clears it; one that keeps them does not.
     */
    var refused: String? = null

    /** Set by the last renewal that kept the tokens; holds only while its token is the current one. */
    var pause: Pause? = null

    /** Set from the start of a sign-out until a sign-in commits or the sign-out fails: no token goes out. */
    @Volatile
    var closing: Boolean = false

    /**
     * The record to hand tokens out from: [unsaved] once written (else [Failure.Fixed.STORAGE] for
     * tokens), [cached], or the vault's.
     */
    suspend fun loaded(): View {
        val pending = unsaved
        val known = cached
        return when {
            pending == null && known != null -> View.Present(known)
            pending == null -> read()
            written(pending) -> View.Present(pending)
            pending is SessionRecord.SignedIn -> View.Failed(Failure.Fixed.STORAGE)
            else -> View.Present(pending)
        }
    }

    /** The latest record this process knows, written or not: what sign-out and status start from. */
    suspend fun latest(): View {
        val known = unsaved ?: cached
        return if (known != null) View.Present(known) else read()
    }

    private suspend fun read(): View =
        try {
            decoded(vault.read(ref))
        } catch (ignoredLost: VaultLost) {
            // Its key is gone or its bytes fail authentication: it never comes back.
            View.Failed(Failure.Fixed.LOST)
        } catch (ignoredUnavailable: IOException) {
            // Not now; the file stays and is read again next time.
            View.Failed(Failure.Fixed.UNREADABLE)
        }

    /** What a read gave: nothing saved, bytes that are not a record (lost for good), or the record, remembered. */
    private fun decoded(bytes: ByteArray?): View {
        val record = bytes?.let(::decodedRecord)
        return when {
            bytes == null -> View.Failed(Failure.Fixed.MISSING)
            record == null -> View.Failed(Failure.Fixed.LOST)
            else -> View.Present(record).also { cached = record }
        }
    }

    /**
     * Writes [record]; `true` when the vault took it. A record over [MAX_SESSION_RECORD_BYTES] is
     * not given to the vault at all. Remembers nothing.
     */
    suspend fun persisted(record: SessionRecord): Boolean {
        val bytes = record.encoded()
        return bytes.size <= MAX_SESSION_RECORD_BYTES && stored(bytes)
    }

    private suspend fun stored(bytes: ByteArray): Boolean =
        try {
            vault.write(ref, bytes)
            true
        } catch (ignoredFailure: IOException) {
            // The vault keeps what it had; the caller decides what that means.
            false
        }

    /** Writes [record] up to [attempts] times; remembered when the vault took it. */
    suspend fun written(
        record: SessionRecord,
        attempts: Int = 1,
    ): Boolean {
        var tries = 0
        var done = false
        while (!done && tries < attempts) {
            done = persisted(record)
            tries += 1
        }
        if (done) remember(record)
        return done
    }

    /**
     * Like [written], but a record every write failed for is kept as [unsaved], to be written
     * before anything goes out.
     */
    suspend fun saved(
        record: SessionRecord,
        attempts: Int,
    ): Boolean = written(record, attempts).also { if (!it) unsaved = record }

    /**
     * A record left [SessionRecord.Refreshing] by another run: what that refresh did is not known,
     * so its tokens are never used.
     */
    suspend fun setAside(record: SessionRecord.Refreshing) {
        saved(SessionRecord.NeedsSignIn(record.registration, SignInReason.UNCERTAIN), attempts = 1)
    }

    /** [record] is on disk now. */
    fun remember(record: SessionRecord) {
        cached = record
        unsaved = null
    }
}
