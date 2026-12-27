package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.ChatGpt
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import dev.phoneagent.core.model.chatgpt.ChatGptSessions
import dev.phoneagent.core.model.chatgpt.ChatGptVault
import dev.phoneagent.core.model.chatgpt.HostIdStore
import dev.phoneagent.core.model.chatgpt.SessionState
import dev.phoneagent.core.model.chatgpt.SignOutResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The app's ChatGPT sign-ins: core's sign-in code over the sealed [records] and this install's host
 * id in [noBackupDir]. One per process, as every request of a sign-in must go through the one place
 * that renews its tokens.
 *
 * Making it does no I/O, so it may be made on the main thread: [builder] first runs, on [io], when a
 * sign-in is first used. What a sign-in starts (a renewal, a sign-out) outlives its caller, in a
 * scope as long as the process.
 */
internal class ChatGptSignIns(
    private val records: ChatGptVaultFiles,
    noBackupDir: Lazy<File>,
    private val io: CoroutineDispatcher,
    builder: ChatGptBuilder = ChatGptBuilder.OPENAI,
) {
    private val chatGpt =
        lazy {
            builder.build(
                FileVault(records, io),
                HostIdFile(noBackupDir, io),
                io,
                CoroutineScope(SupervisorJob() + io),
            )
        }

    /** The process's sign-in code; every call gives the same one. */
    suspend fun chatGpt(): ChatGpt = withContext(io) { chatGpt.value }

    /** The sessions of [chatGpt]. */
    suspend fun sessions(): ChatGptSessions = chatGpt().sessions

    /** Signs [ref] out: from its start no request goes out with it. Its record stays for signing in again. */
    suspend fun signOut(ref: SecretRef): SignOutEnd = endOf(sessions().signOut(ref))

    /** Signs [ref] out and deletes its record. */
    suspend fun delete(ref: SecretRef): SignInRemoved {
        val deletion = sessions().delete(ref)
        return SignInRemoved(endOf(deletion.signOut), deletion.deleted)
    }

    private val attempts = ConcurrentHashMap<SecretRef, Int>()

    /**
     * How often signing in under [ref] began or ended in this process: a count that differs from an
     * earlier one tells that what the sign-in allows may have changed since.
     */
    fun signInsOf(ref: SecretRef): Int = attempts[ref] ?: 0

    /** Signing in under [ref] begins or ends ([signInsOf]). */
    fun signingIn(ref: SecretRef) {
        attempts.merge(ref, 1, Int::plus)
    }

    /** Whether requests with the sign-in [ref] can go out now, as this phone knows it. */
    suspend fun access(ref: SecretRef): PlanAccess = accessOf(sessions().status(ref).state)

    /**
     * The sign-ins kept on this phone, oldest first, signed out ones included until they are
     * deleted; `null` when they cannot be listed now. Sends nothing.
     */
    suspend fun kept(): List<KeptSignIn>? {
        val refs =
            try {
                withContext(io) { records.refs() }
            } catch (ignoredUnlisted: IOException) {
                // There may be some; the caller says that they cannot be shown.
                return null
            }
        return refs
            .map { ref ->
                val status = sessions().status(ref)
                KeptSignIn(ref, status.email, accessOf(status.state), status.createdAtMs)
            }.sortedWith(compareBy({ it.sinceMs ?: Long.MAX_VALUE }, { it.ref.value }))
    }
}

/** Where the user sees and limits how much of their plan this app uses. */
internal const val PLAN_USAGE_PAGE = ChatGptEndpoints.USAGE_PAGE

/**
 * A sign-in kept on this phone.
 *
 * @property ref the sign-in.
 * @property email the account's address, `null` when ChatGPT told none or the record cannot be read.
 * @property access whether requests with it can go out.
 * @property sinceMs when the user first signed in with it, in epoch milliseconds, `null` when unknown.
 */
internal data class KeptSignIn(
    val ref: SecretRef,
    val email: String?,
    val access: PlanAccess,
    val sinceMs: Long?,
) {
    /** Without the address: it is personal data, and this may end up in a log. */
    override fun toString(): String = "KeptSignIn($access)"
}

private fun accessOf(state: SessionState): PlanAccess =
    when (state) {
        SessionState.SIGNED_IN -> PlanAccess.READY

        SessionState.PLAN_DISABLED -> PlanAccess.PLAN_OFF

        SessionState.UNREADABLE -> PlanAccess.UNREADABLE

        SessionState.NEEDS_SIGN_IN,
        SessionState.SIGNING_OUT,
        SessionState.SIGNED_OUT,
        SessionState.MISSING,
        SessionState.LOST,
        -> PlanAccess.SIGN_IN_NEEDED
    }

/** What signing out of ChatGPT came to. */
internal enum class SignOutEnd {
    /** Signed out, and ChatGPT confirmed it. */
    CONFIRMED,

    /** Signed out here, but ChatGPT did not confirm it: the user can remove the connection in its settings. */
    UNCONFIRMED,

    /** Nothing changed: the sign-in is still good. */
    NOT_SIGNED_OUT,

    /** No request goes out any more, but that could not be saved: signing out again finishes it. */
    INCOMPLETE,
}

/**
 * What deleting a sign-in came to.
 *
 * @property signOut the sign-out before it.
 * @property deleted whether its record is gone.
 */
internal data class SignInRemoved(
    val signOut: SignOutEnd,
    val deleted: Boolean,
)

private fun endOf(result: SignOutResult): SignOutEnd =
    when (result) {
        SignOutResult.CONFIRMED -> SignOutEnd.CONFIRMED
        SignOutResult.UNCONFIRMED -> SignOutEnd.UNCONFIRMED
        SignOutResult.NOT_SIGNED_OUT -> SignOutEnd.NOT_SIGNED_OUT
        SignOutResult.INCOMPLETE -> SignOutEnd.INCOMPLETE
    }

/** Whether requests with a ChatGPT sign-in can go out ([ChatGptSignIns.access]), and what it takes if not. */
internal enum class PlanAccess {
    /** They can. */
    READY,

    /** Signed in, but the user did not let this app use the plan: signing in again can. */
    PLAN_OFF,

    /** There is no sign-in, or it ended: the user has to sign in. */
    SIGN_IN_NEEDED,

    /** Its record cannot be read now, and may be later. */
    UNREADABLE,
}

/** Builds core's sign-in code: against OpenAI in the app, against a local issuer in tests. */
internal fun interface ChatGptBuilder {
    /** As [ChatGpt.create]. */
    fun build(
        vault: ChatGptVault,
        hostIds: HostIdStore,
        io: CoroutineDispatcher,
        scope: CoroutineScope,
    ): ChatGpt

    companion object {
        /** Sign-in with OpenAI. */
        val OPENAI: ChatGptBuilder = ChatGptBuilder(ChatGpt::create)
    }
}
