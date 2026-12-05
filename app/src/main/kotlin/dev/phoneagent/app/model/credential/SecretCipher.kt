package dev.phoneagent.app.model.credential

import android.os.Build
import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import android.security.KeyStoreException as AndroidKeystoreError

/**
 * Authenticated encryption of stored secrets under one device-bound key. [KeystoreCipher] is the
 * app's (Android Keystore); tests use a software AES-GCM one, so tampering and AAD checks are real.
 */
internal interface SecretCipher {
    /** Encrypts [plain] bound to [aad]; creates the key the first time it is needed. */
    fun seal(
        plain: ByteArray,
        aad: ByteArray,
    ): Sealed

    /**
     * Decrypts [sealed] bound to [aad]. Never creates a key: a missing or replaced key, a wrong
     * [aad] and a failed tag throw a [CipherUnreadable.permanent] one; a Keystore failing for now
     * throws one that is not ([cipherUnreadable]), as does a missing key that the Keystore cannot
     * tell from a failure ([KeystoreCipher]).
     */
    fun open(
        sealed: Sealed,
        aad: ByteArray,
    ): ByteArray
}

/** An AES-GCM result: the 12-byte [iv] and the [ciphertext] with its 16-byte tag. */
internal class Sealed(
    val iv: ByteArray,
    val ciphertext: ByteArray,
)

/**
 * A stored secret that cannot be decrypted. When [permanent] it never will be: the key is gone or
 * replaced (Keystore cleared, restored on another device), or the data does not match the key or
 * the AAD (damaged, copied under another ref). Otherwise the Keystore failed for now and the same
 * file may open on a later try. The message names only the cause's class: crypto messages can
 * quote key material.
 */
internal class CipherUnreadable(
    cause: Throwable?,
    val permanent: Boolean,
) : Exception(
        "stored secret cannot be decrypted${if (permanent) "" else " for now"} " +
            "(${cause?.javaClass?.name ?: "bad format"})",
    )

/**
 * [failure] of the Keystore while opening a secret: permanent when it says the key or the data is
 * gone for good, otherwise one that may pass, so the file is kept.
 * - Permanent: a key invalidated for good ([KeyPermanentlyInvalidatedException]), a failed tag
 *   ([AEADBadTagException]), and an [UnrecoverableKeyException] with no cause (what the Keystore's
 *   key lookup makes of an invalidated key).
 * - A Keystore error wrapped as the direct cause ([AndroidKeystoreError], under an
 *   [UnrecoverableKeyException], an [java.security.InvalidKeyException] or a [ProviderException]):
 *   from API 33, permanent only when its public code says the key does not exist or is corrupted;
 *   a service, Binder or lock failure may pass. Before API 33 there is no public code, so it may
 *   pass.
 * - Anything else, [KeyStoreException] and a wrapper with another cause among them, may pass.
 */
internal fun cipherUnreadable(failure: Exception): CipherUnreadable =
    CipherUnreadable(failure, permanent = goneForGood(failure))

private fun goneForGood(failure: Exception): Boolean =
    when (failure) {
        is KeyPermanentlyInvalidatedException, is AEADBadTagException -> true
        is UnrecoverableKeyException -> failure.cause == null || keystoreSaysGone(failure.cause)
        else -> keystoreSaysGone(failure.cause)
    }

/** Whether [cause] is a Keystore error whose public code says the key does not exist or is corrupted. */
private fun keystoreSaysGone(cause: Throwable?): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        cause is AndroidKeystoreError &&
        cause.numericErrorCode.let {
            it == AndroidKeystoreError.ERROR_KEY_DOES_NOT_EXIST || it == AndroidKeystoreError.ERROR_KEY_CORRUPTED
        }
