package dev.phoneagent.app.model.credential

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException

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
     * throws one that is not ([cipherUnreadable]).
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
 * [failure] of the Keystore while opening a secret. Permanent only for a key invalidated for good
 * ([KeyPermanentlyInvalidatedException]), a key entry that cannot be recovered
 * ([UnrecoverableKeyException]) and a failed tag ([AEADBadTagException]); every other failure,
 * [KeyStoreException] and [ProviderException] among them, may pass, so the file is kept.
 */
internal fun cipherUnreadable(failure: Exception): CipherUnreadable =
    CipherUnreadable(
        failure,
        permanent =
            failure is KeyPermanentlyInvalidatedException ||
                failure is UnrecoverableKeyException ||
                failure is AEADBadTagException,
    )
