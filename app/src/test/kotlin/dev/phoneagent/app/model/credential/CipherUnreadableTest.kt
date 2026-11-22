package dev.phoneagent.app.model.credential

import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.NoSuchAlgorithmException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException

@RunWith(AndroidJUnit4::class)
class CipherUnreadableTest {
    @Test
    fun aKeyInvalidatedForGoodIsPermanent() {
        assertTrue(cipherUnreadable(KeyPermanentlyInvalidatedException()).permanent)
    }

    @Test
    fun aKeyThatCannotBeRecoveredIsPermanent() {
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

    private companion object {
        const val MARKER = "cipher-message-marker"
        val AAD = "aad".toByteArray()
        val OTHER_AAD = "other".toByteArray()
    }
}
