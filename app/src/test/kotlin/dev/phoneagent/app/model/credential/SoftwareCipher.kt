package dev.phoneagent.app.model.credential

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [SecretCipher] with a software AES-256-GCM key, standing in for the Keystore on the JVM. GCM is
 * real, so tampering, a swapped AAD and a replaced key really fail. [forget] and [lose] simulate a
 * cleared Keystore (a new key, or none); [refuseSeal] a Keystore that refuses to create keys, and
 * [sealFailure] one that fails in a way nobody expects (thrown as is). [openFailure] is a Keystore
 * failure each open meets, mapped as the Keystore cipher maps it. [onSeal] runs as each seal starts,
 * on the sealing thread, before anything is checked or counted.
 */
internal class SoftwareCipher : SecretCipher {
    private var key: SecretKey? = newKey()
    var refuseSeal: Boolean = false
    var sealFailure: RuntimeException? = null
    var openFailure: Exception? = null
    var onSeal: () -> Unit = {}
    var seals: Int = 0
        private set

    override fun seal(
        plain: ByteArray,
        aad: ByteArray,
    ): Sealed {
        onSeal()
        if (refuseSeal) throw GeneralSecurityException("keystore refused")
        sealFailure?.let { throw it }
        seals++
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key ?: newKey().also { key = it })
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plain)
        return Sealed(cipher.iv, ciphertext)
    }

    override fun open(
        sealed: Sealed,
        aad: ByteArray,
    ): ByteArray {
        val current = keyToOpen()
        return try {
            decrypt(current, sealed, aad)
        } catch (e: GeneralSecurityException) {
            // Like the Keystore cipher: unreadable, named by class only.
            throw cipherUnreadable(e)
        }
    }

    private fun keyToOpen(): SecretKey {
        openFailure?.let { throw cipherUnreadable(it) }
        return key ?: throw CipherUnreadable(null, permanent = true)
    }

    private fun decrypt(
        current: SecretKey,
        sealed: Sealed,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, current, GCMParameterSpec(128, sealed.iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed.ciphertext)
    }

    /** The key is replaced, as after a restore onto another device. */
    fun forget() {
        key = newKey()
    }

    /** The key is gone, as after the Keystore was cleared. */
    fun lose() {
        key = null
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}
