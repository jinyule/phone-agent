package dev.phoneagent.app.model.credential

import dev.phoneagent.app.model.TEMP_SUFFIX
import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.CredentialResolver
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The API keys of the configured providers (model-layer §2, §4.1), one file per [SecretRef] in
 * [directory], sealed by [cipher]. The app keeps it in `noBackupFilesDir`, while the non-secret
 * settings live in `filesDir`: the manifest turns backup and device transfer off, but if settings
 * ever arrive without their keys (a restore, a cleared Keystore), every key reads as
 * [CredentialStatus.UNREADABLE] or [CredentialStatus.MISSING] and the UI asks for it again. A key
 * never becomes an empty secret. On API 30, while keys are stored and the Keystore key that sealed
 * them reads as missing, a key entered again is not stored ([SealingKeyMissing]): that Keystore key
 * may only have failed to be reached. If it is gone for good, clearing the saved keys
 * (`ModelServices.clearKeys`) lets the next one be stored.
 *
 * File format: one version byte (1), the 12-byte IV, then the ciphertext with its 16-byte tag.
 * The AAD is `phoneagent-credential-v1:` plus the ref, so a file copied under another ref does not
 * open. Files are named by the SHA-256 of the ref and replaced atomically ([writeAtomically]).
 *
 * Keys never reach logs, exception messages or `toString`: failures name the ref only.
 *
 * [directory] is resolved when a key is first read, written or listed, not when the store is made:
 * making one does no disk I/O, so it may happen on the main thread. [put], [remove], [status],
 * [statusAnd] and [retainOnly] block, and callers run them on a background thread; [secret] reads on [io].
 * Callers also run [put], [remove] and [retainOnly] one at a time, as [KeystoreCipher] requires of a
 * seal and the write of its record.
 */
internal class CredentialStore(
    private val directory: Lazy<File>,
    val cipher: SecretCipher,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : CredentialResolver {
    /** A store in [dir], which is already known. */
    constructor(
        dir: File,
        cipher: SecretCipher,
        io: CoroutineDispatcher = Dispatchers.IO,
    ) : this(lazyOf(dir), cipher, io)

    private val dir: File get() = directory.value

    /**
     * Stores [key] under [ref], replacing what was there. Throws when it cannot be sealed (Keystore)
     * or written ([IOException]); the previous file then stays. The copy of [key] given to the
     * cipher is zeroed either way.
     */
    fun put(
        ref: SecretRef,
        key: String,
    ) {
        val plain = key.toByteArray(Charsets.UTF_8)
        val sealed =
            try {
                cipher.seal(plain, aad(ref))
            } finally {
                plain.fill(0)
            }
        writeAtomically(fileOf(ref), CredentialFormat.encode(sealed))
    }

    /** Deletes the key under [ref]; nothing happens when there is none. */
    fun remove(ref: SecretRef) {
        fileOf(ref).delete()
    }

    /** Whether the key under [ref] can be read; decrypts it to find out and forgets it. */
    fun status(ref: SecretRef): CredentialStatus =
        when (val read = read(ref)) {
            is Read.Key -> {
                read.plain.fill(0)
                CredentialStatus.PRESENT
            }

            Read.Missing -> {
                CredentialStatus.MISSING
            }

            Read.Unreadable -> {
                CredentialStatus.UNREADABLE
            }
        }

    /**
     * The [status] of the key under [ref], and whether [test] holds for it, from one decryption: a
     * key is [CredentialStatus.PRESENT] only when this very read tested it. A key that cannot be
     * read is never tested (`false`).
     */
    fun statusAnd(
        ref: SecretRef,
        test: (String) -> Boolean,
    ): Pair<CredentialStatus, Boolean> =
        when (val read = read(ref)) {
            is Read.Key -> {
                try {
                    CredentialStatus.PRESENT to test(read.plain.toString(Charsets.UTF_8))
                } finally {
                    read.plain.fill(0)
                }
            }

            Read.Missing -> {
                CredentialStatus.MISSING to false
            }

            Read.Unreadable -> {
                CredentialStatus.UNREADABLE to false
            }
        }

    /**
     * Deletes every stored key whose ref is not in [keep]: what a save interrupted between writing
     * a new key and the settings, or between the settings and deleting the old key, leaves behind.
     * Only called once settings have loaded successfully. Returns whether none of them is left: a
     * key that could not be deleted, or not even looked up, stays, unused, for the next call. No
     * directory means no keys; a directory that cannot be listed or reached (its parent not
     * searchable), or whose listing fails part way, may still hold some, so that is `false`.
     */
    fun retainOnly(keep: Set<SecretRef>): Boolean {
        val kept = keep.mapTo(HashSet()) { fileOf(it).name }
        val files = filesIn(dir) ?: return false
        return files
            .filter { STORED_NAME.matches(it.name.removeSuffix(TEMP_SUFFIX)) && it.name !in kept }
            .map(::deleted)
            .all { it }
    }

    /**
     * The key of [credential]: `null` for [Credential.None]. A missing or unreadable key, and a
     * ChatGPT sign-in (not available yet), throw [ModelError.Auth] naming the ref only. An API key
     * has nothing to refresh, so [rejected] changes nothing.
     */
    override suspend fun secret(
        credential: Credential,
        rejected: SecretValue?,
    ): SecretValue? =
        when (credential) {
            Credential.None -> {
                null
            }

            is Credential.ChatGptPlan -> {
                throw ModelError.Auth("ChatGPT sign-in is not supported yet (${credential.sessionRef})")
            }

            is Credential.ApiKey -> {
                SecretValue(key(credential.secretRef))
            }
        }

    /** Nothing to do: a stored API key is never refused for good, only a ChatGPT plan token is. */
    override suspend fun refused(
        credential: Credential,
        value: SecretValue,
    ) = Unit

    private suspend fun key(ref: SecretRef): String =
        when (val read = withContext(io) { read(ref) }) {
            is Read.Key -> read.plain.toString(Charsets.UTF_8).also { read.plain.fill(0) }
            Read.Missing -> throw ModelError.Auth("no API key is stored for $ref; enter it again")
            Read.Unreadable -> throw ModelError.Auth("the API key stored for $ref cannot be read; enter it again")
        }

    private fun read(ref: SecretRef): Read =
        try {
            decoded(ref, fileOf(ref).readBytes())
        } catch (ignoredNoFile: FileNotFoundException) {
            // No key under this ref.
            Read.Missing
        } catch (ignoredUnreadable: IOException) {
            // The file is there but cannot be read: enter the key again, like any unreadable key.
            Read.Unreadable
        }

    private fun decoded(
        ref: SecretRef,
        bytes: ByteArray,
    ): Read {
        val sealed = CredentialFormat.decode(bytes) ?: return Read.Unreadable
        return try {
            Read.Key(cipher.open(sealed, aad(ref)))
        } catch (ignoredUnreadable: CipherUnreadable) {
            // Reported as a status; its class-only message adds nothing for the user.
            Read.Unreadable
        }
    }

    private fun fileOf(ref: SecretRef): File = File(dir, sha256Hex(ref.value) + SUFFIX)

    private sealed interface Read {
        class Key(
            val plain: ByteArray,
        ) : Read

        data object Missing : Read

        data object Unreadable : Read
    }
}

/** Whether a stored key can be used. */
internal enum class CredentialStatus {
    /** Stored and readable. */
    PRESENT,

    /** Nothing stored under the ref. */
    MISSING,

    /** Stored but cannot be decrypted (Keystore cleared, another device, damaged); enter it again. */
    UNREADABLE,
}

/** The bytes of one credential file. */
internal object CredentialFormat {
    private const val VERSION: Byte = 1
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16

    fun encode(sealed: Sealed): ByteArray {
        require(sealed.iv.size == IV_BYTES) { "AES-GCM IV must be $IV_BYTES bytes" }
        return byteArrayOf(VERSION) + sealed.iv + sealed.ciphertext
    }

    /** The sealed secret in [bytes], or `null` for an unknown version or a file too short to hold one. */
    fun decode(bytes: ByteArray): Sealed? =
        if (bytes.size < 1 + IV_BYTES + TAG_BYTES || bytes[0] != VERSION) {
            null
        } else {
            Sealed(bytes.copyOfRange(1, 1 + IV_BYTES), bytes.copyOfRange(1 + IV_BYTES, bytes.size))
        }
}

/**
 * Whether [file] is gone: deleted now, or not there. One that cannot be deleted, or not even looked
 * up (its directory not searchable), may still be there.
 */
private fun deleted(file: File): Boolean {
    try {
        Files.deleteIfExists(file.toPath())
    } catch (ignoredLeft: IOException) {
        // Access denied included: the key may be left, and the next call tries again.
        return false
    }
    return true
}

/**
 * Whether [dir] may hold a stored key: a key's file is there, or [dir] cannot be listed or reached,
 * or its listing fails part way. A file being written does not count; it never was a stored key.
 */
internal fun storedKeysIn(dir: File): Boolean = filesIn(dir)?.any { STORED_NAME.matches(it.name) } ?: true

/**
 * The files in [dir]: none when there is no directory, `null` when it cannot be listed or reached,
 * or its listing fails part way.
 */
private fun filesIn(dir: File): List<File>? =
    try {
        Files.newDirectoryStream(dir.toPath()).use { entries -> entries.map(Path::toFile) }
    } catch (ignoredNone: NoSuchFileException) {
        // No directory: no keys.
        emptyList()
    } catch (ignoredUnlisted: IOException) {
        // There, or not known to be gone, but it cannot be listed: keys may be left.
        null
    } catch (ignoredPartWay: DirectoryIteratorException) {
        // Listed in part: the rest may hold keys.
        null
    }

private fun sha256Hex(text: String): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> (byte.toInt() and BYTE_MASK).toString(HEX).padStart(2, '0') }

private fun aad(ref: SecretRef): ByteArray = (AAD_PREFIX + ref.value).toByteArray(Charsets.UTF_8)

private const val BYTE_MASK = 0xff
private const val HEX = 16

private const val AAD_PREFIX = "phoneagent-credential-v1:"
private const val SUFFIX = ".bin"

private val STORED_NAME = Regex("[0-9a-f]{64}\\.bin")
