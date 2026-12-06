package dev.phoneagent.app.model.credential

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.model.SecretRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.Provider
import java.security.ProviderException
import java.security.Security

/**
 * The ciphers on the Android Keystore's own provider while its service is not registered (not
 * started yet, or crashed). Each API version reports that its own way: API 30 and API 31 to 34
 * fail on the missing service inside the framework, API 35 and later say so.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [30, 32, 33, 36])
class KeystoreServiceAbsenceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val software = SoftwareCipher()
    private val ref = SecretRef("chatgpt-1")

    @Test
    fun aSignInRecordCannotBeReadForNowAndStays() =
        withoutKeystoreService {
            val dir = temp.newFolder("chatgpt")
            ChatGptVaultFiles(dir, software).store(ref, RECORD.toByteArray())

            val read = runCatching { ChatGptVaultFiles(dir, KeystoreCipher(ALIAS)).load(ref) }

            assertEquals(Result.success(true), read.map { it is VaultRead.Unavailable })
            assertEquals(RECORD, text(ChatGptVaultFiles(dir, software).load(ref)))
        }

    @Test
    fun aSignInRecordIsNotStoredTheOldOneStaysAndTheNewOneIsWiped() =
        withoutKeystoreService {
            val dir = temp.newFolder("chatgpt")
            ChatGptVaultFiles(dir, software).store(ref, RECORD.toByteArray())
            val newer = "newer synthetic record".toByteArray()

            val stored = runCatching { ChatGptVaultFiles(dir, KeystoreCipher(ALIAS)).store(ref, newer) }

            assertEquals(IOException::class.java, stored.exceptionOrNull()?.javaClass)
            assertTrue(newer.all { it == 0.toByte() })
            assertEquals(RECORD, text(ChatGptVaultFiles(dir, software).load(ref)))
        }

    @Test
    fun anApiKeyCannotBeReadForNowAndStays() =
        withoutKeystoreService {
            val dir = temp.newFolder("keys")
            val keyRef = SecretRef("api-key/openai/1")
            CredentialStore(dir, software).put(keyRef, KEY)
            val keystore = KeystoreCipher(ALIAS)
            val sealed = software.seal(byteArrayOf(1), AAD)

            val status = runCatching { CredentialStore(dir, keystore).status(keyRef) }
            val opened = runCatching { keystore.open(sealed, AAD) }

            assertEquals(Result.success(CredentialStatus.UNREADABLE), status)
            assertEquals(false, (opened.exceptionOrNull() as? CipherUnreadable)?.permanent)
            assertEquals(CredentialStatus.PRESENT, CredentialStore(dir, software).status(keyRef))
        }

    @Test
    fun anApiKeyIsNotSealedAndTheFailureIsTheKeystoresOwn() =
        withoutKeystoreService {
            val sealed = runCatching { KeystoreCipher(ALIAS).seal(byteArrayOf(1), AAD) }

            // What saving a provider takes for a Keystore failure (not saved), not a crash.
            assertEquals(ProviderException::class.java, sealed.exceptionOrNull()?.javaClass)
        }

    /** Runs [body] with the Keystore provider of this API version installed and its service absent. */
    private fun withoutKeystoreService(body: () -> Unit) {
        val keystore2 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val provider =
            Class
                .forName(if (keystore2) KEYSTORE2_PROVIDER else KEYSTORE1_PROVIDER)
                .getConstructor()
                .newInstance() as Provider
        val installed = Security.addProvider(provider) > 0
        try {
            assertEquals(provider.javaClass, Security.getProvider("AndroidKeyStore").javaClass)
            val lookup = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            assertNull(lookup.invoke(null, if (keystore2) KEYSTORE2_SERVICE else KEYSTORE1_SERVICE))
            body()
        } finally {
            if (installed) Security.removeProvider(provider.name)
        }
    }

    // Asserted before use, so a wrong outcome fails an assertion rather than a cast.
    private fun text(read: VaultRead): String {
        assertTrue("$read", read is VaultRead.Record)
        return String((read as VaultRead.Record).bytes)
    }

    private companion object {
        const val ALIAS = "phoneagent.test"
        const val RECORD = "synthetic sign-in record"
        const val KEY = "synthetic-api-key"
        const val KEYSTORE1_PROVIDER = "android.security.keystore.AndroidKeyStoreProvider"
        const val KEYSTORE2_PROVIDER = "android.security.keystore2.AndroidKeyStoreProvider"
        const val KEYSTORE1_SERVICE = "android.security.keystore"
        const val KEYSTORE2_SERVICE = "android.system.keystore2.IKeystoreService/default"
        val AAD = "aad".toByteArray()
    }
}
