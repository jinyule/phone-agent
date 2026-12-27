package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.VaultRead
import dev.phoneagent.app.model.credential.isVaultRef
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.ChatGptVault
import dev.phoneagent.core.model.chatgpt.VaultLost
import dev.phoneagent.core.model.chatgpt.VaultUnavailable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * The sign-in code's vault over the sealed [files], every call on [io]. A record that cannot be read
 * for now is [VaultUnavailable], never a missing or lost one: the sign-in is kept and tried again
 * later, where a missing one would be registered anew. Messages carry the reason [files] give, which
 * names a cause's class only.
 *
 * A ref that [files] refuse ([isVaultRef]), as settings edited by hand may name one, has no record:
 * nothing is read or deleted for it, and writing one fails like any other write.
 */
internal class FileVault(
    private val files: ChatGptVaultFiles,
    private val io: CoroutineDispatcher,
) : ChatGptVault {
    override suspend fun read(ref: SecretRef): ByteArray? =
        when (val found = if (isVaultRef(ref)) withContext(io) { files.load(ref) } else VaultRead.Missing) {
            is VaultRead.Record -> found.bytes
            VaultRead.Missing -> null
            is VaultRead.Unavailable -> throw VaultUnavailable("the sign-in $ref cannot be read now: ${found.reason}")
            is VaultRead.Lost -> throw VaultLost("the sign-in $ref can never be read again: ${found.reason}")
        }

    /** As [ChatGptVault.write]; [record] is consumed ([ChatGptVaultFiles.store]). */
    override suspend fun write(
        ref: SecretRef,
        record: ByteArray,
    ) {
        if (!isVaultRef(ref)) {
            record.fill(0)
            throw IOException("no sign-in record can be kept under such a ref")
        }
        withContext(io) { files.store(ref, record) }
    }

    override suspend fun delete(ref: SecretRef) {
        if (isVaultRef(ref)) withContext(io) { files.remove(ref) }
    }
}
