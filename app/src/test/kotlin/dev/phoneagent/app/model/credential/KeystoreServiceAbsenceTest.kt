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
import java.lang.reflect.InvocationTargetException
import java.security.Provider
import java.security.ProviderException
import java.security.Security
import javax.crypto.SecretKey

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

            val read =
                runCatching { ChatGptVaultFiles(dir, KeystoreCipher(ALIAS, sealedRecords = NO_RECORDS)).load(ref) }

            assertEquals(Result.success(true), read.map { it is VaultRead.Unavailable })
            assertEquals(RECORD, text(ChatGptVaultFiles(dir, software).load(ref)))
        }

    @Test
    fun aSignInRecordIsNotStoredTheOldOneStaysAndTheNewOneIsWiped() =
        withoutKeystoreService {
            val dir = temp.newFolder("chatgpt")
            ChatGptVaultFiles(dir, software).store(ref, RECORD.toByteArray())
            val newer = "newer synthetic record".toByteArray()

            val stored =
                runCatching {
                    ChatGptVaultFiles(
                        dir,
                        KeystoreCipher(ALIAS, sealedRecords = NO_RECORDS),
                    ).store(ref, newer)
                }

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
            val keystore = KeystoreCipher(ALIAS, sealedRecords = NO_RECORDS)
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
            val sealed = runCatching { KeystoreCipher(ALIAS, sealedRecords = NO_RECORDS).seal(byteArrayOf(1), AAD) }

            // What saving a provider takes for a Keystore failure (not saved), not a crash.
            assertEquals(ProviderException::class.java, sealed.exceptionOrNull()?.javaClass)
        }

    /**
     * API 30 makes a key only after deleting any under its alias, through the same `KeyStore`, so a
     * missing service fails key creation in `KeyStore.delete2`. Robolectric cannot load the
     * framework's `Credentials` on API 30, so the NullPointerException comes from the real
     * `KeyStore` the framework makes with no service, and is thrown where the key is made.
     */
    @Test
    @Config(sdk = [30])
    fun aFirstSealOnApi30FailsAsTheKeystoresOwnAndTheOldRecordStays() =
        withoutKeystoreService {
            val missing = keystore1DeleteWithoutService()
            val dir = temp.newFolder("chatgpt")
            ChatGptVaultFiles(dir, software).store(ref, RECORD.toByteArray())
            val newer = "newer synthetic record".toByteArray()
            val slot = SoftwareSlot().apply { beforeCreate = { throw missing } }

            // The record is the software cipher's: nothing is sealed under ALIAS yet.
            val sealed = runCatching { KeystoreCipher(ALIAS, slot, NO_RECORDS).seal(byteArrayOf(1), AAD) }
            val stored =
                runCatching { ChatGptVaultFiles(dir, KeystoreCipher(ALIAS, slot, NO_RECORDS)).store(ref, newer) }

            assertEquals(ProviderException::class.java, sealed.exceptionOrNull()?.javaClass)
            assertEquals(IOException::class.java, stored.exceptionOrNull()?.javaClass)
            assertEquals(true, stored.exceptionOrNull()?.message?.endsWith("(java.security.ProviderException)"))
            assertNull(stored.exceptionOrNull()?.cause)
            assertTrue(newer.all { it == 0.toByte() })
            assertEquals(RECORD, text(ChatGptVaultFiles(dir, software).load(ref)))
            assertEquals(0, slot.creates)
        }

    /**
     * Deleting the key fails as the Keystore's own failure, not as the framework's exception. On API
     * 30 the real `KeyStore.delete2` failure is thrown where the key is deleted, as above.
     */
    @Test
    fun deletingTheKeyFailsAsTheKeystoresOwn() =
        withoutKeystoreService {
            val slot =
                if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
                    val missing = keystore1DeleteWithoutService()
                    SoftwareSlot().apply { beforeDelete = { throw missing } }
                } else {
                    AndroidKeySlot(ALIAS)
                }

            val deleted = runCatching { KeystoreCipher(ALIAS, slot, NO_RECORDS).delete() }

            assertEquals(ProviderException::class.java, deleted.exceptionOrNull()?.javaClass)
        }

    /**
     * API 30's ciphers start through a `KeyStore` of their own, not the key lookup's: when the
     * service goes away between the two, the key is found and the encryption fails to start in
     * `KeyStore.begin`. Sealing fails as the Keystore's own failure, as when the lookup fails.
     */
    @Test
    @Config(sdk = [30])
    fun anApi30SealWhoseEncryptionCannotStartFailsAsTheKeystoresOwnAndTheOldRecordStays() =
        withKeystore1Ciphers {
            var lookups = 0
            val slot = keystore1KeySlot().apply { afterLookup = { lookups++ } }
            val dir = temp.newFolder("chatgpt")
            ChatGptVaultFiles(dir, software).store(ref, RECORD.toByteArray())
            val newer = "newer synthetic record".toByteArray()

            val sealed = runCatching { KeystoreCipher(ALIAS, slot, NO_RECORDS).seal(byteArrayOf(1), AAD) }
            val sealLookups = lookups
            val stored =
                runCatching { ChatGptVaultFiles(dir, KeystoreCipher(ALIAS, slot, NO_RECORDS)).store(ref, newer) }

            assertEquals(ProviderException::class.java, sealed.exceptionOrNull()?.javaClass)
            assertEquals("$KEYSTORE1.begin", topFrame(sealed.exceptionOrNull()?.cause))
            assertEquals(1, sealLookups)
            assertEquals(IOException::class.java, stored.exceptionOrNull()?.javaClass)
            assertEquals(true, stored.exceptionOrNull()?.message?.endsWith("(java.security.ProviderException)"))
            assertNull(stored.exceptionOrNull()?.cause)
            assertTrue(newer.all { it == 0.toByte() })
            assertEquals(RECORD, text(ChatGptVaultFiles(dir, software).load(ref)))
            assertEquals(0, slot.creates)
        }

    /** The same on the read side: the decryption fails to start in `KeyStore.begin`, unreadable for now. */
    @Test
    @Config(sdk = [30])
    fun anApi30OpenWhoseDecryptionCannotStartCannotReadForNow() =
        withKeystore1Ciphers {
            var lookups = 0
            val slot = keystore1KeySlot().apply { afterLookup = { lookups++ } }
            val sealed = software.seal(byteArrayOf(1), AAD)

            val opened = runCatching { KeystoreCipher(ALIAS, slot, NO_RECORDS).open(sealed, AAD) }

            val unreadable = opened.exceptionOrNull()
            assertTrue("$unreadable", unreadable is CipherUnreadable)
            assertEquals(false, (unreadable as CipherUnreadable).permanent)
            assertEquals(
                "stored secret cannot be decrypted for now (java.lang.NullPointerException)",
                unreadable.message,
            )
            assertNull(unreadable.cause)
            assertEquals(1, lookups)
        }

    /** A slot whose key is a real API 30 Keystore key under [ALIAS], as the key lookup answers it. */
    private fun keystore1KeySlot(): SoftwareSlot {
        val key =
            Class
                .forName(KEYSTORE1_SECRET_KEY)
                .getConstructor(String::class.java, Int::class.javaPrimitiveType, String::class.java)
                .newInstance("USRSKEY_$ALIAS", -1, "AES") as SecretKey
        return SoftwareSlot().apply { current = key }
    }

    /**
     * Runs [body] as [withoutKeystoreService] on API 30, with the Keystore's ciphers first: API 30
     * offers them from a provider of its own, whose constructor is not public.
     */
    private fun withKeystore1Ciphers(body: () -> Unit) =
        withoutKeystoreService {
            val ciphers =
                Class
                    .forName(KEYSTORE1_CIPHERS)
                    .getDeclaredConstructor()
                    .apply { isAccessible = true }
                    .newInstance() as Provider
            val installed = Security.insertProviderAt(ciphers, 1) > 0
            try {
                assertTrue(installed)
                body()
            } finally {
                if (installed) Security.removeProvider(ciphers.name)
            }
        }

    private fun topFrame(thrown: Throwable?): String? =
        thrown?.stackTrace?.firstOrNull()?.let { "${it.className}.${it.methodName}" }

    /**
     * What API 30's `KeyStore.delete` throws while the Keystore service is not registered, as
     * deleting or creating a key calls it; its top frame is asserted before use.
     */
    private fun keystore1DeleteWithoutService(): NullPointerException {
        val type = Class.forName(KEYSTORE1)
        val keystore = type.getMethod("getInstance").invoke(null)
        val delete = type.getMethod("delete", String::class.java, Int::class.javaPrimitiveType)
        val thrown =
            try {
                delete.invoke(keystore, "USRPKEY_$ALIAS", -1)
                null
            } catch (failed: InvocationTargetException) {
                // The framework's own exception, unwrapped from the reflective call.
                failed.targetException
            }
        assertTrue("$thrown", thrown is NullPointerException)
        val npe = thrown as NullPointerException
        val top = npe.stackTrace.first()
        assertEquals("$KEYSTORE1.delete2", "${top.className}.${top.methodName}")
        return npe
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
        const val KEYSTORE1 = "android.security.KeyStore"
        const val KEYSTORE1_PROVIDER = "android.security.keystore.AndroidKeyStoreProvider"
        const val KEYSTORE1_CIPHERS = "android.security.keystore.AndroidKeyStoreBCWorkaroundProvider"
        const val KEYSTORE1_SECRET_KEY = "android.security.keystore.AndroidKeyStoreSecretKey"
        const val KEYSTORE2_PROVIDER = "android.security.keystore2.AndroidKeyStoreProvider"
        const val KEYSTORE1_SERVICE = "android.security.keystore"
        const val KEYSTORE2_SERVICE = "android.system.keystore2.IKeystoreService/default"
        val AAD = "aad".toByteArray()
    }
}
