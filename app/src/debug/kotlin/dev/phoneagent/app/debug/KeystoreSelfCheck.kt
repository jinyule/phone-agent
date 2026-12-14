package dev.phoneagent.app.debug

import android.os.Build
import dev.phoneagent.app.model.credential.AndroidKeySlot
import dev.phoneagent.app.model.credential.CipherUnreadable
import dev.phoneagent.app.model.credential.KeySlot
import dev.phoneagent.app.model.credential.KeystoreCipher
import dev.phoneagent.app.model.credential.Sealed
import dev.phoneagent.core.ExcludeFromCoverage
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.SecureRandom

/**
 * Checks [KeystoreCipher] on the device, under a test alias of its own (the credential key is
 * never touched): a sealed secret opens again, a wrong AAD, a tampered ciphertext and a deleted
 * key all fail as a [CipherUnreadable.permanent] one, except a deleted key on API 30, which fails
 * as one that may pass ([KeystoreCipher]). Returns `PASS`, or `FAIL: <step>` naming exception
 * classes only. The test key is deleted afterwards; a failure to delete it does not change the
 * result, and the next check deletes it again.
 */
@ExcludeFromCoverage(reason = "AndroidKeyStore is not available on the JVM; run on a device through the debug provider")
internal object KeystoreSelfCheck {
    private const val ALIAS = "phoneagent.credentials.selfcheck"
    private const val SECRET_BYTES = 32

    fun run(slot: KeySlot = AndroidKeySlot(ALIAS)): String {
        val cipher = KeystoreCipher(ALIAS, slot) { false } // Its own alias: nothing sealed under it is kept.
        return try {
            steps(cipher)
        } catch (e: GeneralSecurityException) {
            // A Keystore step that should have worked refused.
            "FAIL: ${e.javaClass.name}"
        } catch (e: ProviderException) {
            // Keystore-internal failures arrive unchecked.
            "FAIL: ${e.javaClass.name}"
        } catch (e: CipherUnreadable) {
            // A secret that should have opened did not.
            "FAIL: ${e.message}"
        } finally {
            deleteTestKey(cipher)
        }
    }

    /** Deletes the test key if the Keystore lets it; what the checks found is the result either way. */
    private fun deleteTestKey(cipher: KeystoreCipher) {
        try {
            cipher.delete()
        } catch (
            @Suppress("SwallowedException") refused: GeneralSecurityException,
        ) {
            // The Keystore refused: the key stays until the next check.
        } catch (
            @Suppress("SwallowedException") failed: ProviderException,
        ) {
            // The service is not running or failed inside: the same.
        }
    }

    private fun steps(cipher: KeystoreCipher): String {
        val plain = ByteArray(SECRET_BYTES).also { SecureRandom().nextBytes(it) }
        val aad = "selfcheck".toByteArray()
        val sealed = cipher.seal(plain, aad)
        val missingKeyIsPermanent = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val tampered = Sealed(sealed.iv, sealed.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })
        val failures =
            listOfNotNull(
                "round trip".takeUnless { cipher.open(sealed, aad).contentEquals(plain) },
                "IV length ${sealed.iv.size}".takeUnless { sealed.iv.size == IV_BYTES },
                "wrong AAD".takeUnless { refuses(forGood = true) { cipher.open(sealed, "other".toByteArray()) } },
                "tampered ciphertext".takeUnless { refuses(forGood = true) { cipher.open(tampered, aad) } },
                "deleted key".takeUnless {
                    cipher.delete()
                    refuses(forGood = missingKeyIsPermanent) { cipher.open(sealed, aad) }
                },
            )
        return if (failures.isEmpty()) "PASS" else "FAIL: ${failures.joinToString()}"
    }

    /** Whether [open] fails as a [CipherUnreadable], permanent exactly when [forGood]; opening fails the step. */
    private inline fun refuses(
        forGood: Boolean,
        open: () -> ByteArray,
    ): Boolean =
        try {
            open()
            false
        } catch (e: CipherUnreadable) {
            // What this step expects, if it is as permanent as expected.
            e.permanent == forGood
        }

    private const val IV_BYTES = 12
}
