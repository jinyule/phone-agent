package dev.phoneagent.app.model.credential

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.phoneagent.core.ExcludeFromCoverage
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [SecretCipher] on one AES-256-GCM key in [slot], the Android Keystore under [alias]. The key needs
 * neither user authentication nor an unlocked device (tasks run in the background) and is not in
 * StrongBox. [seal] creates it when it is missing, one seal at a time per alias; [open] never
 * does, so a cleared Keystore or a restore onto another device reads as a permanent
 * [CipherUnreadable], never as an empty secret.
 *
 * [open] translates each Keystore call where it is made: what the provider throws goes through
 * [cipherUnreadable], and a Keystore service that is not running may pass. A missing key is
 * permanent from API 31 (keystore2 reports only a key that is not there as missing). On API 30 the
 * Keystore also reports a key it failed to reach as missing, so there it may pass: the record is
 * kept, and the user can reset it explicitly. For the same reason [seal] on API 30 makes no key
 * while [sealedRecords] says records sealed under [alias] may be stored: making one would replace a
 * key that may still be there and lose those records for good. It throws [SealingKeyMissing], a
 * [ProviderException], instead: a later seal tries again, and if the key is gone for good, only
 * deleting those records lets a seal make a new one (for the API keys, `ModelServices.clearKeys`).
 * [seal] and [delete] throw a [ProviderException] for a service that is not running, as for any
 * other Keystore-internal failure.
 *
 * Callers seal a secret and write the record that holds it as one step: no other seal or deletion
 * under [alias] in between. [sealedRecords] cannot see a record sealed and not yet written, so on API
 * 30 a seal in between that found the key missing would make a new one, and that record would never
 * open. [CredentialStore] relies on the keys lock of `ModelServices`; [ChatGptVaultFiles] takes a
 * lock of its own.
 *
 * A service that is not running is an [IllegalStateException] from API 35; before that the
 * framework throws a [NullPointerException] on the service it did not find ([isServiceMissing]).
 */
internal class KeystoreCipher(
    val alias: String = ALIAS,
    private val slot: KeySlot = AndroidKeySlot(alias),
    /**
     * Whether any record sealed under [alias] may be stored: `true` also when the records cannot be
     * listed. Asked only on API 30, before a key is made.
     */
    val sealedRecords: () -> Boolean,
) : SecretCipher {
    override fun seal(
        plain: ByteArray,
        aad: ByteArray,
    ): Sealed {
        val key = writing { slot.key() ?: created() }
        return writing { encrypt(key, plain, aad) }
    }

    override fun open(
        sealed: Sealed,
        aad: ByteArray,
    ): ByteArray {
        val key =
            keystore { slot.key() }
                ?: throw CipherUnreadable(null, permanent = !missingKeyMayBeUnreached(Build.VERSION.SDK_INT))
        return keystore { decrypt(key, sealed, aad) }
    }

    /**
     * A new key, unless another seal under [alias] made one meanwhile: creating replaces the key, so
     * two first seals must not both create, or the first one's secret could never be opened again.
     * On API 30 a key that reads as missing may only have failed to be reached; while records sealed
     * with it may be stored, this throws [SealingKeyMissing] instead of replacing it.
     */
    private fun created(): SecretKey =
        synchronized(creationLock(alias)) {
            slot.key() ?: run {
                if (missingKeyMayBeUnreached(Build.VERSION.SDK_INT) && sealedRecords()) {
                    throw SealingKeyMissing()
                }
                slot.create()
            }
        }

    private fun encrypt(
        key: SecretKey,
        plain: ByteArray,
        aad: ByteArray,
    ): Sealed {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plain)
        return Sealed(cipher.iv, ciphertext)
    }

    private fun decrypt(
        key: SecretKey,
        sealed: Sealed,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed.iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed.ciphertext)
    }

    /**
     * Deletes the key; every secret sealed with it becomes unreadable. Throws what the Keystore
     * throws, and a [ProviderException] for a service that is not running.
     */
    fun delete() {
        writing { slot.delete() }
    }

    companion object {
        /** The API keys' key. */
        const val ALIAS: String = "phoneagent.credentials.v1"

        /** The ChatGPT sign-in records' key, apart from the API keys'. */
        const val CHATGPT_ALIAS: String = "phoneagent.chatgpt.v1"
    }
}

/**
 * What [KeystoreCipher.seal] throws on API 30 when its key reads as missing while records sealed
 * with it may be stored, apart from every other Keystore failure (a plain [ProviderException]).
 * The key may only have failed to be reached, and a later seal may go through; or it is gone for
 * good, and no seal under the alias does until those records are deleted. The two cannot be told
 * apart on API 30.
 */
internal class SealingKeyMissing : ProviderException(KEY_NOT_REACHED)

/**
 * The one key a [KeystoreCipher] uses. Each call throws what the Keystore throws; the cipher
 * translates it.
 */
internal interface KeySlot {
    /** The key, or `null` when the Keystore says there is none. */
    fun key(): SecretKey?

    /** Makes a new key, replacing any. */
    fun create(): SecretKey

    /** Deletes the key; nothing when there is none. */
    fun delete()
}

/** [KeySlot] in the Android Keystore under [alias]. */
@ExcludeFromCoverage(reason = "AndroidKeyStore is not available on the JVM; checked by the debug keystore self-check")
internal class AndroidKeySlot(
    private val alias: String,
) : KeySlot {
    override fun key(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    override fun create(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build(),
        )
        return generator.generateKey()
    }

    override fun delete() {
        keyStore().deleteEntry(alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
}

/** [call] into the Keystore, its failures thrown as a [CipherUnreadable]. */
@Suppress("TooGenericExceptionCaught") // Only the framework's own missing-service NPE is caught; see below.
private inline fun <T> keystore(call: () -> T): T =
    try {
        call()
    } catch (refused: GeneralSecurityException) {
        // Wrong key, AAD or tag, or a Keystore failing for now: unreadable, named by class only.
        throw cipherUnreadable(refused)
    } catch (failed: ProviderException) {
        // Keystore-internal failures arrive unchecked; the file is kept unless the cause says otherwise.
        throw cipherUnreadable(failed)
    } catch (notRunning: IllegalStateException) {
        // The Keystore service is not running (not started yet, or crashed): for now.
        throw CipherUnreadable(notRunning, permanent = false)
    } catch (nullService: NullPointerException) {
        // The same before API 35; any other NullPointerException is a bug and passes on.
        throw if (isServiceMissing(nullService)) CipherUnreadable(nullService, permanent = false) else nullService
    }

/**
 * [call] into the Keystore to seal or delete: a service that is not running is thrown as a
 * [ProviderException], which every caller already takes for a Keystore-internal failure.
 */
@Suppress("TooGenericExceptionCaught") // Only the framework's own missing-service NPE is caught; see below.
private inline fun <T> writing(call: () -> T): T =
    try {
        call()
    } catch (notRunning: IllegalStateException) {
        // The Keystore service is not running (not started yet, or crashed).
        throw ProviderException(SERVICE_NOT_RUNNING, notRunning)
    } catch (nullService: NullPointerException) {
        // The same before API 35; any other NullPointerException is a bug and passes on.
        throw if (isServiceMissing(nullService)) ProviderException(SERVICE_NOT_RUNNING, nullService) else nullService
    }

/**
 * Whether a key the Keystore reports as missing on API [sdk] may still be there: API 30's Keystore
 * also reports a key it failed to reach as missing; from API 31 keystore2 reports only a key that is
 * not there. [KeystoreCipher.open] and [KeystoreCipher.seal] both decide by it.
 */
internal fun missingKeyMayBeUnreached(sdk: Int): Boolean = sdk <= Build.VERSION_CODES.R

/** Whether [npe] is a Keystore service that is not registered, on this device's API. */
private fun isServiceMissing(npe: NullPointerException): Boolean =
    isServiceMissing(npe.stackTrace, Build.VERSION.SDK_INT)

/**
 * Whether a NullPointerException thrown with [stack] on API [sdk] is how API 30 to 34 report a
 * Keystore service that is not registered: the framework calls the service through the `null` it
 * looked up, so the failing frame, the top one, is the framework's own; a frame of it further
 * down means the NullPointerException came from something it called.
 *
 * API 30's `android.security.KeyStore` keeps that `null` and fails at the first call this cipher
 * makes through it: a key lookup (`contains`), a cipher's start (`begin`), or key creation and
 * deletion, both of which first delete the alias's entries (`delete2`; creation reaches
 * `generateKeyInternal` only after that call went through the same service). From API 31,
 * `KeyStore2.getService` fails before every call. From API 35 the framework checks for it and
 * throws an [IllegalStateException], so no NullPointerException is the service's.
 */
internal fun isServiceMissing(
    stack: Array<StackTraceElement>,
    sdk: Int,
): Boolean {
    val top = stack.firstOrNull() ?: return false
    return when {
        sdk <= Build.VERSION_CODES.R -> top.className == KEYSTORE1 && top.methodName in KEYSTORE1_SERVICE_CALLS
        sdk <= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> top.className == KEYSTORE2 && top.methodName == KEYSTORE2_LOOKUP
        else -> false
    }
}

/** One lock per alias, for the whole process: every [KeystoreCipher] under an alias shares it. */
private val creationLocks = ConcurrentHashMap<String, Any>()

private fun creationLock(alias: String): Any = creationLocks.computeIfAbsent(alias) { Any() }

private const val KEYSTORE1 = "android.security.KeyStore"
private val KEYSTORE1_SERVICE_CALLS = setOf("contains", "delete2", "begin")
private const val KEYSTORE2 = "android.security.KeyStore2"
private const val KEYSTORE2_LOOKUP = "getService"
private const val SERVICE_NOT_RUNNING = "the Keystore service is not running"
private const val KEY_NOT_REACHED = "the Keystore did not find the key that sealed the stored records"
private const val PROVIDER = "AndroidKeyStore"
private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val TAG_BITS = 128
private const val KEY_BITS = 256
