package dev.phoneagent.app.model.chatgpt

import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.model.chatgpt.HostIdStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/**
 * This install's ChatGPT host id in `noBackupFilesDir/chatgpt-host-id`: a backup never carries it to
 * another phone, which would then pass for this one. The file is the id as plain text (it is not a
 * secret), replaced atomically ([writeAtomically]).
 *
 * It keeps text and checks nothing: whoever reads it decides whether it is a host id. Only a missing
 * file reads as none saved; any other failure is thrown, so an id that cannot be read now is never
 * taken for a missing one and replaced.
 *
 * All of its disk I/O is on [io], finding [noBackupDir] included, so it may be made and called on the
 * main thread.
 */
internal class HostIdFile(
    noBackupDir: Lazy<File>,
    private val io: CoroutineDispatcher,
) : HostIdStore {
    private val file by lazy { File(noBackupDir.value, FILE_NAME) }

    override suspend fun read(): String? =
        withContext(io) {
            try {
                String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
            } catch (ignoredNoFile: NoSuchFileException) {
                // None was saved yet.
                null
            }
        }

    override suspend fun write(value: String) {
        withContext(io) { writeAtomically(file, value.toByteArray(Charsets.UTF_8)) }
    }
}

private const val FILE_NAME = "chatgpt-host-id"
