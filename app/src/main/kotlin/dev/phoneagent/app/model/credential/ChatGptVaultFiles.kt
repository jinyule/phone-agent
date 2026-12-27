package dev.phoneagent.app.model.credential

import dev.phoneagent.app.model.writeAtomically
import dev.phoneagent.core.model.SecretRef
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap

/**
 * The ChatGPT sign-in records, one file per [SecretRef] in [dir], sealed by [cipher]: opaque bytes,
 * which the sign-in code encodes and decodes. The app keeps [dir] in `noBackupFilesDir` apart from
 * the API keys ([chatGptVaultDir], [credentialsDir]), so [CredentialStore.retainOnly] never sees
 * these files and an API key file never opens as a record, nor a record as an API key.
 *
 * File format: [CredentialFormat] (version byte, IV, ciphertext with its tag) of at most
 * [MAX_RECORD_BYTES] of record. The AAD is `phoneagent-chatgpt-v1:` plus the ref, so a file copied
 * under another ref does not open. A file is named by the hex of its ref's UTF-8 bytes, so [refs]
 * lists them without opening any, and is replaced atomically ([writeAtomically]).
 *
 * Records never reach logs or exception messages: failures name the ref and a cause's class only.
 *
 * [store] seals a record and writes it, and [remove] deletes one, under one lock per [dir] for the
 * whole process, as [KeystoreCipher] requires: a store cannot look for the records sealed with its
 * key while another record is sealed and not yet written.
 *
 * [dir] is resolved when a record is first read, written, deleted or listed, not when this is made:
 * making one does no disk I/O, so it may happen on the main thread. Every call blocks.
 */
internal class ChatGptVaultFiles(
    private val directory: Lazy<File>,
    val cipher: SecretCipher,
) {
    /** Records in [dir], which is already known. */
    constructor(
        dir: File,
        cipher: SecretCipher,
    ) : this(lazyOf(dir), cipher)

    private val dir: File get() = directory.value

    /** The record under [ref]; see [VaultRead]. Never throws for a file it cannot use. */
    fun load(ref: SecretRef): VaultRead =
        try {
            opened(recordFileBytes(fileOf(ref).toPath()), ref)
        } catch (ignoredNoFile: NoSuchFileException) {
            // Nothing stored under this ref.
            VaultRead.Missing
        } catch (unreadable: IOException) {
            // The file is there but cannot be read now; it stays for a later try.
            VaultRead.Unavailable(unreadable.javaClass.name)
        }

    /**
     * Replaces the record under [ref] with [record], or throws [IOException] and leaves the old file:
     * when it cannot be sealed (the Keystore failed) or written. [record] is consumed: it is all
     * zeros once this returns or throws. Over [MAX_RECORD_BYTES] it is not stored at all.
     */
    fun store(
        ref: SecretRef,
        record: ByteArray,
    ) {
        try {
            require(record.size <= MAX_RECORD_BYTES) { "a sign-in record is at most $MAX_RECORD_BYTES bytes" }
            synchronized(writeLock()) { writeAtomically(fileOf(ref), CredentialFormat.encode(sealed(record, ref))) }
        } finally {
            record.fill(0)
        }
    }

    /**
     * Deletes the record under [ref]; nothing when there is none. Throws [IOException] when it cannot
     * be deleted or the directory cannot be reached, so it may still be there.
     */
    fun remove(ref: SecretRef) {
        val path = fileOf(ref).toPath()
        try {
            synchronized(writeLock()) { Files.deleteIfExists(path) }
        } catch (
            @Suppress("SwallowedException") failed: IOException,
        ) {
            // Named by class only, like every failure here; the ref says which record.
            throw IOException("the sign-in record for $ref cannot be deleted (${failed.javaClass.name})")
        }
    }

    /**
     * The refs that have a record file, readable or not; none when there is no directory yet.
     * Throws [IOException] when the directory cannot be listed: an empty set always means no records.
     */
    fun refs(): Set<SecretRef> = refsIn(dir)

    /** The lock of [dir]'s writes, which every [ChatGptVaultFiles] on [dir] in this process shares. */
    private fun writeLock(): Any = writeLocks.computeIfAbsent(dir.absolutePath) { Any() }

    /** [bytes] of a file opened as a record: `null` (too long) and a bad format are lost for good. */
    private fun opened(
        bytes: ByteArray?,
        ref: SecretRef,
    ): VaultRead {
        val sealed = bytes?.let(CredentialFormat::decode) ?: return VaultRead.Lost(BAD_FORMAT)
        return try {
            VaultRead.Record(cipher.open(sealed, aad(ref)))
        } catch (unreadable: CipherUnreadable) {
            // Its class-only message is all that is said about it.
            if (unreadable.permanent) VaultRead.Lost(unreadable.message) else VaultRead.Unavailable(unreadable.message)
        }
    }

    private fun sealed(
        record: ByteArray,
        ref: SecretRef,
    ): Sealed =
        try {
            cipher.seal(record, aad(ref))
        } catch (
            @Suppress("SwallowedException") refused: GeneralSecurityException,
        ) {
            // The Keystore did not seal it: a failed write, named by class only. Not the cause:
            // crypto messages can quote key material.
            throw IOException("the sign-in record for $ref cannot be sealed (${refused.javaClass.name})")
        } catch (
            @Suppress("SwallowedException") refused: ProviderException,
        ) {
            // Keystore-internal failures arrive unchecked; named by class only, as above.
            throw IOException("the sign-in record for $ref cannot be sealed (${refused.javaClass.name})")
        }

    private fun fileOf(ref: SecretRef): File =
        File(
            dir,
            refBytes(ref).joinToString("") { byte -> (byte.toInt() and BYTE_MASK).toString(HEX).padStart(2, '0') } +
                SUFFIX,
        )

    private fun aad(ref: SecretRef): ByteArray = AAD_PREFIX.toByteArray(Charsets.UTF_8) + refBytes(ref)
}

/**
 * The UTF-8 bytes of [ref], which name its file and end its AAD. Refuses a ref that is not
 * well-formed text (an unpaired surrogate would become the same bytes as a `?`, and two refs would
 * share one record) or longer than [MAX_REF_BYTES].
 */
private fun refBytes(ref: SecretRef): ByteArray {
    val encoded =
        try {
            Charsets.UTF_8
                .newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(ref.value))
        } catch (notText: CharacterCodingException) {
            throw IllegalArgumentException("a sign-in ref must be well-formed text", notText)
        }
    val bytes = ByteArray(encoded.remaining()).also { encoded.get(it) }
    require(bytes.size <= MAX_REF_BYTES) { "a sign-in ref is at most $MAX_REF_BYTES bytes" }
    return bytes
}

/** Whether a sign-in record can be kept under [ref]: every [ChatGptVaultFiles] call refuses one that is not. */
internal fun isVaultRef(ref: SecretRef): Boolean =
    try {
        refBytes(ref)
        true
    } catch (ignoredUnfit: IllegalArgumentException) {
        // Not well-formed text, or too long.
        false
    }

/** The lock of each vault directory's writes, by its absolute path. */
private val writeLocks = ConcurrentHashMap<String, Any>()

/** What [ChatGptVaultFiles.load] found under a ref. Reasons name a cause's class, never content. */
internal sealed interface VaultRead {
    /** No record. */
    data object Missing : VaultRead

    /** A record that cannot be read now (the Keystore or the file failed for now); the file stays. */
    data class Unavailable(
        val reason: String?,
    ) : VaultRead

    /** A record that can never be read: its key is gone, or its bytes fail format or authentication. */
    data class Lost(
        val reason: String?,
    ) : VaultRead

    /**
     * The record's [bytes]: plaintext that now belongs to the caller, which overwrites them with
     * zeros once it has used them. Nothing else holds a copy.
     */
    class Record(
        val bytes: ByteArray,
    ) : VaultRead
}

/** The most bytes a sign-in record may have; the sign-in code never makes a larger one. */
internal const val MAX_RECORD_BYTES: Int = 64 * 1024

/**
 * The bytes of the file at [path], or `null` when it is longer than a record's file can be: one
 * read of at most one byte more than that, whatever size the file had a moment before. Throws
 * [NoSuchFileException] when there is none. (Not `readNBytes`: it needs API 33.)
 */
internal fun recordFileBytes(path: Path): ByteArray? =
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(MAX_FILE_BYTES + 1)
        var size = 0
        while (size < buffer.size) {
            val read = input.read(buffer, size, buffer.size - size)
            if (read < 0) break
            size += read
        }
        buffer.takeIf { size <= MAX_FILE_BYTES }?.copyOf(size)
    }

/**
 * Whether [dir] may hold a sign-in record: a record's file is there, or [dir] cannot be listed. A file
 * being written does not count; it never was a record.
 */
internal fun storedRecordsIn(dir: File): Boolean =
    try {
        refsIn(dir).isNotEmpty()
    } catch (ignoredUnlisted: IOException) {
        // The records cannot be listed: some may be there.
        true
    }

/** [ChatGptVaultFiles.refs] of the records in [dir]. */
private fun refsIn(dir: File): Set<SecretRef> =
    try {
        Files.newDirectoryStream(dir.toPath()).use { entries ->
            entries.mapNotNullTo(HashSet()) { refOf(it.fileName.toString()) }
        }
    } catch (ignoredNoDir: NoSuchFileException) {
        // Nothing was ever stored.
        emptySet()
    } catch (failed: DirectoryIteratorException) {
        // Listing failed part way; its cause is the I/O failure.
        throw failed.cause ?: failed
    }

/**
 * The ref a file named [name] holds, or `null` for any other file (a temporary one among them, and
 * one whose ref the vault would refuse).
 */
private fun refOf(name: String): SecretRef? {
    val hex = name.removeSuffix(SUFFIX)
    if (hex == name || !isRefHex(hex)) return null
    return utf8(ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(HEX).toByte() })
        ?.takeIf { it.isNotBlank() }
        ?.let(::SecretRef)
}

/** Whether [hex] is lower-case hex of 1 to [MAX_REF_BYTES] bytes. */
private fun isRefHex(hex: String): Boolean =
    hex.length % 2 == 0 && hex.length <= 2 * MAX_REF_BYTES && HEX_NAME.matches(hex)

/** [bytes] as UTF-8, or `null` when they are not: not a name this vault writes. */
private fun utf8(bytes: ByteArray): String? =
    try {
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (ignoredNotText: CharacterCodingException) {
        // Some other file in the directory.
        null
    }

private const val AAD_PREFIX = "phoneagent-chatgpt-v1:"
private const val BAD_FORMAT = "bad format"
private const val SUFFIX = ".bin"
private const val MAX_REF_BYTES = 100
private const val BYTE_MASK = 0xff
private const val HEX = 16

/** Version byte, 12-byte IV, a record, 16-byte tag. */
private const val MAX_FILE_BYTES = 1 + 12 + MAX_RECORD_BYTES + 16

private val HEX_NAME = Regex("[0-9a-f]+")
