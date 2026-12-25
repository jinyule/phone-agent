/*
 * Portions adapted from Mika (https://github.com/wangzan101/Mika, commit 9cef375,
 * app/src/main/java/com/wangzan101/mika/cap/phone/shell/adb/AndroidAdb.kt and the WrappedKeyFile
 * class in core/src/main/kotlin/com/wangzan101/mika/core/adb/AdbIdentity.kt).
 * Copyright 2026 wangzan101. Licensed under the Apache License, Version 2.0.
 *
 * Modified by PhoneAgent contributors: English documentation; the wrap is an interface so the file
 * logic is tested without a keystore; a format byte and a fixed 12-byte IV instead of an IV length;
 * AtomicFile writes; an unopenable key reads as unusable (pairing replaces it) instead of absent,
 * and a file there that cannot be opened fails the read instead of reading as absent.
 */
package dev.phoneagent.app.adb

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Log
import dev.phoneagent.core.adb.AdbKeyStore
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** An [AdbKeyStore] whose stored key can be set aside, so that a new one takes its place. */
internal interface AsideKeyStore : AdbKeyStore {
    /**
     * Moves the stored key out of the way, kept as the only backup; afterwards [read] returns
     * `null`. Does nothing when nothing is stored; throws [IOException] when it cannot.
     */
    @Throws(IOException::class)
    fun setAside()

    /** Whether any key is there: the stored one, or one set aside. */
    fun holdsAny(): Boolean

    /**
     * Deletes the stored key, every key set aside and what sealed them; afterwards [read] returns
     * `null` and the next [write] starts anew. Tries all of it, then throws [IOException] when some
     * of it is still there.
     */
    @Throws(IOException::class)
    fun delete()
}

/** The key that sealed a stored adb key is gone (a keystore reset): nothing it sealed opens again. */
internal class WrapKeyLost(
    message: String,
) : GeneralSecurityException(message)

/**
 * Seals the stored adb key and opens it again; both throw [GeneralSecurityException] when they
 * cannot, or [ProviderException] for a failure inside the Android Keystore (it reports those
 * unchecked).
 */
internal interface KeyWrap {
    /** [plain] encrypted and authenticated, IV included. */
    @Throws(GeneralSecurityException::class, IOException::class)
    fun seal(plain: ByteArray): ByteArray

    /**
     * What [seal] was given. Fails for good with [WrapKeyLost] when the sealing key is gone, and
     * with [AEADBadTagException] when [sealed] is not what [seal] returned (damaged, or sealed
     * under another key); any other failure may pass.
     */
    @Throws(GeneralSecurityException::class, IOException::class)
    fun open(sealed: ByteArray): ByteArray

    /** Deletes the sealing key, if there is one: nothing sealed so far opens again; [seal] makes a new one. */
    @Throws(GeneralSecurityException::class, IOException::class)
    fun forget()
}

/**
 * The adb private key (PKCS#8), sealed by [wrap], in [file]: app-private storage that is never
 * backed up or transferred (`noBackupFilesDir`). Its path is resolved on the first storage
 * operation. The file is a format byte followed by what [KeyWrap.seal] returned, written through
 * [AtomicFile], so a crash leaves the old key or the new one.
 *
 * Nothing is stored ([read] is `null`) only when neither the file nor the backup [AtomicFile]
 * restores in its place is there. Only a file that can never be opened reads as unusable bytes: the
 * sealing key is gone ([WrapKeyLost]), the sealed key does not authenticate (`AEADBadTagException`),
 * or the file is empty or has another format byte. A launch (`AdbIdentity.loadStoredOrCreate`) then
 * leaves the file as it is and asks for pairing again; pairing sets it aside ([setAside]) for a new
 * identity. Any other failure to open, a file that is there but cannot be opened (no permission,
 * not a file) or a checked or Keystore-internal failure to unseal it, fails [read] with
 * [IOException] and leaves the file, so a later read may open it. A key that cannot be sealed fails
 * [write] with [IOException] and leaves the file as it was. A key that did not reach the disk fails
 * [write] with [IOException] too, and leaves the file as it was: the new file is synced before
 * `AtomicFile.finishWrite`, which only logs a failed sync, and a failed sync undoes the write; the
 * file is read back afterwards, since `finishWrite` only logs a failed close or rename as well.
 *
 * [setAside] renames the file to `<name>.unreadable-<ms since the epoch>` and deletes earlier ones:
 * pairing again sets an identity that cannot be read now aside instead of waiting for it. [delete]
 * leaves none of them, nor the key that sealed them: what a deleted file leaves on the flash then
 * cannot be opened.
 */
internal class SealedFileKeyStore(
    file: Lazy<File>,
    private val wrap: KeyWrap,
    /** Flushes what was written to [out] to the disk, or throws [IOException]; tests make it fail. */
    private val sync: (out: FileOutputStream) -> Unit = { it.fd.sync() },
    /** Makes the [AtomicFile] of [file]; tests make it fail. */
    private val atomicFile: (File) -> AtomicFile = ::AtomicFile,
) : AsideKeyStore {
    private val file by file

    override fun read(): ByteArray? = readOrNull()?.let(::unseal)

    override fun setAside() {
        if (!stored(file)) return
        asides(file).forEach(File::delete)
        val aside = File(file.path + ASIDE + System.currentTimeMillis())
        // With only the backup there, that is the stored key.
        val current = if (file.exists()) file else backup(file)
        if (!current.renameTo(aside)) throw IOException("cannot set the stored adb key aside")
        // What AtomicFile left of an earlier write would come back as the stored key.
        atomicFile(file).delete()
        if (stored(file)) throw IOException("a file of the stored adb key is still in its place")
    }

    override fun holdsAny(): Boolean = stored(file) || asides(file).isNotEmpty()

    override fun delete() {
        // With the backup and the unfinished write AtomicFile keeps next to it.
        atomicFile(file).delete()
        asides(file).forEach(File::delete)
        forget(wrap)
        if (holdsAny()) throw IOException("a file of the adb key is still there")
    }

    override fun write(pkcs8: ByteArray) {
        val bytes = byteArrayOf(FORMAT) + seal(pkcs8)
        file.parentFile?.mkdirs()
        val atomic = atomicFile(file)
        val out = atomic.startWrite()
        try {
            writeDurably(out, bytes)
        } catch (failed: IOException) {
            // Keeps the previous key, if any: a half-written or unsynced file must never replace it.
            atomic.failWrite(out)
            throw failed
        }
        atomic.finishWrite(out)
        requireStored(atomic, bytes)
    }

    /** Writes [bytes] to [out] and syncs it; a failed sync throws `SyncFailedException`, an [IOException]. */
    private fun writeDurably(
        out: FileOutputStream,
        bytes: ByteArray,
    ) {
        out.write(bytes)
        sync(out)
    }

    /**
     * The stored bytes; `null` only when neither [file] nor the backup [AtomicFile] restores in its
     * place is there, and the first identity is created and written.
     */
    private fun readOrNull(): ByteArray? =
        try {
            atomicFile(file).readFully()
        } catch (cannotOpen: FileNotFoundException) {
            // AtomicFile reports a file it cannot open as it does no file: one that is there is kept.
            if (stored(file)) throw IOException("cannot open the stored adb key file now", cannotOpen)
            null
        }

    private fun unseal(stored: ByteArray): ByteArray =
        if (stored.isEmpty() || stored[0] != FORMAT) {
            unusable("the stored adb key file is empty or of an unknown format")
        } else {
            open(stored.copyOfRange(1, stored.size))
        }

    private fun open(sealed: ByteArray): ByteArray =
        try {
            wrap.open(sealed)
        } catch (ignoredKeyLost: WrapKeyLost) {
            // Nothing opens the key any more; replacing it is the only way on.
            unusable("the key that sealed the stored adb key is gone")
        } catch (ignoredBadTag: AEADBadTagException) {
            // Damaged, or sealed under another key: no later try opens it either.
            unusable("the stored adb key does not authenticate")
        } catch (failed: GeneralSecurityException) {
            throw IOException("cannot open the adb key now", failed)
        } catch (keystoreInternal: ProviderException) {
            // The Keystore's own failures arrive unchecked; the same as a checked refusal.
            throw IOException("cannot open the adb key now", keystoreInternal)
        }

    /** Logs which way the stored key is unusable, nothing of the file, and reads as [UNUSABLE]. */
    private fun unusable(why: String): ByteArray {
        Log.w(TAG, "$why; only pairing again replaces it")
        return UNUSABLE
    }

    private fun seal(pkcs8: ByteArray): ByteArray =
        try {
            wrap.seal(pkcs8)
        } catch (failed: GeneralSecurityException) {
            throw IOException("cannot seal the adb key", failed)
        } catch (keystoreInternal: ProviderException) {
            // The Keystore's own failures arrive unchecked; the same as a checked refusal.
            throw IOException("cannot seal the adb key", keystoreInternal)
        }

    private companion object {
        const val TAG = "PhoneAgentBuiltinAdb"

        /** Version of the file layout. */
        const val FORMAT: Byte = 1

        /** No PKCS#8 key is empty, so the identity reads as not usable. */
        val UNUSABLE = ByteArray(0)
    }
}

/** Between the key file's name and the time in the name of a key set aside. */
private const val ASIDE = ".unreadable-"

/** After the key file's name, the backup [AtomicFile] restores in its place when it reads. */
private const val BACKUP = ".bak"

/** The backup of [file] [AtomicFile] restores in its place. */
private fun backup(file: File): File = File(file.path + BACKUP)

/** Whether [file], or the backup [AtomicFile] restores in its place, is there. */
private fun stored(file: File): Boolean = file.exists() || backup(file).exists()

/** Throws [IOException] unless [atomic] holds [bytes]. */
private fun requireStored(
    atomic: AtomicFile,
    bytes: ByteArray,
) {
    val stored =
        try {
            atomic.readFully()
        } catch (unreadable: IOException) {
            // The rename failed and nothing is there, or not a file.
            throw IOException("the adb key was not stored", unreadable)
        }
    if (!stored.contentEquals(bytes)) throw IOException("the adb key was not stored: the file holds other bytes")
}

/** [KeyWrap.forget], whose failures are all [IOException]. */
private fun forget(wrap: KeyWrap) =
    try {
        wrap.forget()
    } catch (failed: GeneralSecurityException) {
        throw IOException("cannot delete the key that sealed the adb key", failed)
    } catch (keystoreInternal: ProviderException) {
        // The Keystore's own failures arrive unchecked; the same as a checked refusal.
        throw IOException("cannot delete the key that sealed the adb key", keystoreInternal)
    }

/** The keys of [file] set aside. */
private fun asides(file: File): List<File> =
    file.absoluteFile.parentFile
        ?.listFiles { other -> other.name.startsWith(file.name + ASIDE) }
        .orEmpty()
        .toList()

/**
 * AES-256-GCM under a key that never leaves the device keystore (`AndroidKeyStore`, alias
 * [alias]), created on the first [seal]. Only works on a device: Robolectric has no keystore.
 */
internal class KeystoreKeyWrap(
    private val alias: String = DEFAULT_ALIAS,
) : KeyWrap {
    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: newKey())
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        val key = existingKey() ?: throw WrapKeyLost("the keystore holds no key '$alias'")
        // Shorter than an IV and a tag: not what seal returned.
        if (sealed.size <
            IV_BYTES + TAG_BITS / Byte.SIZE_BITS
        ) {
            throw AEADBadTagException("a sealed key of ${sealed.size} bytes")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    override fun forget() = keyStore().deleteEntry(alias)

    private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun newKey(): SecretKey {
        val spec =
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build()
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }

    private companion object {
        const val DEFAULT_ALIAS = "phoneagent_adb_key_wrap"
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
