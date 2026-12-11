package dev.phoneagent.app.model.credential

import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.NoSuchAlgorithmException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import android.security.KeyStoreException as AndroidKeystoreError

@RunWith(AndroidJUnit4::class)
class CipherUnreadableTest {
    @Test
    fun aKeyInvalidatedForGoodIsPermanent() {
        assertTrue(cipherUnreadable(KeyPermanentlyInvalidatedException()).permanent)
    }

    @Test
    fun aKeyLookupFailureWithNoCauseIsPermanent() {
        // What the Keystore's key lookup makes of a key invalidated for good.
        assertTrue(cipherUnreadable(UnrecoverableKeyException()).permanent)
    }

    @Test
    fun aKeystoreServiceOrLockErrorWrappedByTheKeyLookupMayPass() {
        val permanent =
            listOf("SYSTEM_ERROR", "UNINITIALIZED", "LOCKED").associateWith {
                permanentWrapped(it, ::lookupFailure)
            }

        assertEquals(mapOf("SYSTEM_ERROR" to ok(false), "UNINITIALIZED" to ok(false), "LOCKED" to ok(false)), permanent)
    }

    @Test
    fun aKeyTheKeystoreSaysIsCorruptedOrGoneIsPermanentWhateverWrapsIt() {
        val permanent =
            mapOf(
                "lookup VALUE_CORRUPTED" to permanentWrapped("VALUE_CORRUPTED", ::lookupFailure),
                "lookup KEY_PERMANENTLY_INVALIDATED" to
                    permanentWrapped(
                        "KEY_PERMANENTLY_INVALIDATED",
                        ::lookupFailure,
                    ),
                "init VALUE_CORRUPTED" to permanentWrapped("VALUE_CORRUPTED", ::initFailure),
                "provider VALUE_CORRUPTED" to permanentWrapped("VALUE_CORRUPTED", ::providerFailure),
            )

        assertEquals(permanent.mapValues { ok(true) }, permanent)
    }

    @Test
    fun aKeyMintFailureMayPassThoughItsPublicCodeAlsoCoversABadKeyBlob() {
        // The public code lumps a busy or unreachable secure hardware in with a bad key blob.
        val busy = keystoreError(KM_ERROR_SECURE_HW_BUSY)
        val badBlob = keystoreError(KM_ERROR_INVALID_KEY_BLOB)
        val permanent =
            mapOf(
                "lookup busy" to runCatching { cipherUnreadable(lookupFailure(busy)).permanent },
                "init busy" to runCatching { cipherUnreadable(initFailure(busy)).permanent },
                "lookup bad blob" to runCatching { cipherUnreadable(lookupFailure(badBlob)).permanent },
                "init bad blob" to runCatching { cipherUnreadable(initFailure(badBlob)).permanent },
            )

        assertEquals(
            listOf(AndroidKeystoreError.ERROR_KEYMINT_FAILURE, AndroidKeystoreError.ERROR_KEYMINT_FAILURE),
            listOf(busy, badBlob).map { (it as AndroidKeystoreError).numericErrorCode },
        )
        assertEquals(permanent.mapValues { ok(false) }, permanent)
    }

    @Test
    fun aKeystoreServiceErrorWrappedByCipherInitMayPass() {
        assertEquals(ok(false), permanentWrapped("SYSTEM_ERROR", ::initFailure))
        assertEquals(ok(false), permanentWrapped("SYSTEM_ERROR", ::providerFailure))
    }

    @Test
    fun aLookupFailureWrappingSomethingElseMayPass() {
        assertFalse(
            cipherUnreadable(UnrecoverableKeyException().apply { initCause(IllegalStateException()) }).permanent,
        )
    }

    @Test
    @Config(sdk = [32])
    fun beforeApi33EveryWrappedKeystoreErrorMayPass() {
        val permanent =
            mapOf(
                "lookup SYSTEM_ERROR" to permanentWrapped("SYSTEM_ERROR", ::lookupFailure),
                "lookup VALUE_CORRUPTED" to permanentWrapped("VALUE_CORRUPTED", ::lookupFailure),
                "init VALUE_CORRUPTED" to permanentWrapped("VALUE_CORRUPTED", ::initFailure),
            )

        assertEquals(permanent.mapValues { ok(false) }, permanent)
        assertTrue(cipherUnreadable(UnrecoverableKeyException()).permanent)
    }

    @Test
    fun aFailedTagIsPermanent() {
        assertTrue(cipherUnreadable(AEADBadTagException()).permanent)
    }

    @Test
    fun aKeystoreThatFailsNowIsNotPermanent() {
        assertFalse(cipherUnreadable(KeyStoreException()).permanent)
    }

    @Test
    fun aKeystoreInternalFailureIsNotPermanent() {
        assertFalse(cipherUnreadable(ProviderException()).permanent)
    }

    @Test
    fun anyOtherCryptoFailureIsNotPermanent() {
        assertFalse(cipherUnreadable(NoSuchAlgorithmException()).permanent)
        assertFalse(cipherUnreadable(InvalidKeyException()).permanent)
        assertFalse(cipherUnreadable(BadPaddingException()).permanent)
    }

    @Test
    fun theMessageNamesTheClassOnlyAndSaysWhetherItMayPass() {
        val permanent = cipherUnreadable(AEADBadTagException("tag $MARKER"))
        val passing = cipherUnreadable(KeyStoreException("busy $MARKER"))

        assertEquals("stored secret cannot be decrypted (javax.crypto.AEADBadTagException)", permanent.message)
        assertEquals("stored secret cannot be decrypted for now (java.security.KeyStoreException)", passing.message)
    }

    @Test
    fun theSoftwareCipherReportsAMissingKeyAndAFailedTagAsPermanent() {
        val cipher = SoftwareCipher()
        val sealed = cipher.seal(byteArrayOf(1, 2, 3), AAD)

        assertTrue(assertThrows(CipherUnreadable::class.java) { cipher.open(sealed, OTHER_AAD) }.permanent)
        cipher.forget()
        assertTrue(assertThrows(CipherUnreadable::class.java) { cipher.open(sealed, AAD) }.permanent)
        cipher.lose()
        assertTrue(assertThrows(CipherUnreadable::class.java) { cipher.open(sealed, AAD) }.permanent)
    }

    @Test
    fun theSoftwareCipherMapsAnInjectedFailureLikeTheKeystoreOne() {
        val cipher = SoftwareCipher()
        val sealed = cipher.seal(byteArrayOf(1, 2, 3), AAD)

        cipher.openFailure = KeyStoreException()
        assertFalse(assertThrows(CipherUnreadable::class.java) { cipher.open(sealed, AAD) }.permanent)
        cipher.openFailure = UnrecoverableKeyException()
        assertTrue(assertThrows(CipherUnreadable::class.java) { cipher.open(sealed, AAD) }.permanent)
        cipher.openFailure = null
        assertEquals(listOf<Byte>(1, 2, 3), cipher.open(sealed, AAD).toList())
    }

    // A failure (a missing method on an old API among them) fails the comparison, not the test run.
    private fun permanentWrapped(
        code: String,
        wrap: (Throwable) -> Exception,
    ): Result<Boolean> = runCatching { cipherUnreadable(wrap(keystoreError(code))).permanent }

    private fun ok(permanent: Boolean): Result<Boolean> = Result.success(permanent)

    private fun lookupFailure(cause: Throwable): Exception =
        UnrecoverableKeyException("lookup refused").apply {
            initCause(cause)
        }

    private fun initFailure(cause: Throwable): Exception = InvalidKeyException("Keystore operation failed", cause)

    private fun providerFailure(cause: Throwable): Exception = ProviderException("Keystore operation failed", cause)

    private companion object {
        const val MARKER = "cipher-message-marker"

        // KeyMint's own error codes, which the Keystore passes on as they are.
        const val KM_ERROR_SECURE_HW_BUSY = -48
        const val KM_ERROR_INVALID_KEY_BLOB = -33
        val AAD = "aad".toByteArray()
        val OTHER_AAD = "other".toByteArray()
    }
}
