package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.core.model.chatgpt.ChatGpt
import dev.phoneagent.core.model.chatgpt.ChatGptSessions
import dev.phoneagent.core.model.chatgpt.ChatGptVault
import dev.phoneagent.core.model.chatgpt.HostIdStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.io.File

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
