package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.ChatGpt
import dev.phoneagent.core.model.chatgpt.ChatGptSessions
import dev.phoneagent.core.model.chatgpt.ChatGptVault
import dev.phoneagent.core.model.chatgpt.HostIdStore
import dev.phoneagent.core.model.chatgpt.SessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File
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
    records: ChatGptVaultFiles,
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
    suspend fun access(ref: SecretRef): PlanAccess =
        when (sessions().status(ref).state) {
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
