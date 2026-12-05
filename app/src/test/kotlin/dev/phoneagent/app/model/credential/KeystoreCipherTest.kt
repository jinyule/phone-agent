package dev.phoneagent.app.model.credential

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.model.SecretRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.security.ProviderException
import java.security.UnrecoverableKeyException

@RunWith(AndroidJUnit4::class)
class KeystoreCipherTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val slot = SoftwareSlot()
    private val cipher = KeystoreCipher(ALIAS, slot)
    private val dir by lazy { temp.newFolder("chatgpt") }
    private val vault by lazy { ChatGptVaultFiles(dir, cipher) }
    private val ref = SecretRef("chatgpt-1")

    private fun store() = vault.store(ref, RECORD.toByteArray(Charsets.UTF_8))

    // Asserted before use, so a wrong outcome fails an assertion rather than a cast.
    private fun loadedText(): String {
        val read = vault.load(ref)
        assertTrue("$read", read is VaultRead.Record)
        return String((read as VaultRead.Record).bytes, Charsets.UTF_8)
    }

    /** What [vault] reads while the key lookup throws [failure]; the record must read again after. */
    private fun readDuringLookupFailure(failure: Exception): Result<VaultRead> {
        store()
        slot.lookupFailure = failure
        val during = runCatching { vault.load(ref) }
        slot.lookupFailure = null
        assertEquals(RECORD, loadedText())
        return during
    }

    @Test
    fun aSealedSecretOpensUnderOneKeyAndAWrongAadOrTagIsPermanent() {
        val sealed = cipher.seal(byteArrayOf(1, 2, 3), AAD)
        val again = cipher.seal(byteArrayOf(4), AAD)
        val tampered = Sealed(sealed.iv, sealed.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() })

        assertEquals(listOf<Byte>(1, 2, 3), cipher.open(sealed, AAD).toList())
        assertEquals(listOf<Byte>(4), cipher.open(again, AAD).toList())
        assertEquals(1, slot.creates)
        assertEquals(Result.success(true), runCatching { unreadable { cipher.open(sealed, OTHER_AAD) }.permanent })
        assertEquals(Result.success(true), runCatching { unreadable { cipher.open(tampered, AAD) }.permanent })
    }

    @Test
    fun aKeystoreServiceThatIsNotRunningLeavesTheRecordForLater() {
        val read = readDuringLookupFailure(IllegalStateException("Could not connect to Keystore service"))

        assertEquals(Result.success(unavailable("java.lang.IllegalStateException")), read)
    }

    @Test
    fun aKeystoreSystemErrorAtLookupLeavesTheRecordForLater() {
        val read = readDuringLookupFailure(wrapped(UnrecoverableKeyException("lookup refused"), "SYSTEM_ERROR"))

        assertEquals(Result.success(unavailable("java.security.UnrecoverableKeyException")), read)
    }

    @Test
    fun aKeystoreInternalFailureAtLookupLeavesTheRecordForLater() {
        val read = readDuringLookupFailure(ProviderException("lookup failed"))

        assertEquals(Result.success(unavailable("java.security.ProviderException")), read)
    }

    @Test
    fun aKeyTheKeystoreReportsCorruptedAtLookupIsLost() {
        val read = readDuringLookupFailure(wrapped(UnrecoverableKeyException("lookup refused"), "VALUE_CORRUPTED"))

        assertTrue("$read", read.getOrNull() is VaultRead.Lost)
    }

    @Test
    fun aMissingKeyIsLost() {
        store()
        slot.delete()

        assertEquals(Result.success(true), runCatching { vault.load(ref) is VaultRead.Lost })
    }

    @Test
    @Config(sdk = [32])
    fun aMissingKeyIsLostFromApi31() {
        store()
        slot.delete()

        assertEquals(Result.success(true), runCatching { vault.load(ref) is VaultRead.Lost })
    }

    @Test
    @Config(sdk = [30])
    fun aMissingKeyOnApi30MayBeAKeystoreFailureSoTheRecordStays() {
        store()
        val key = slot.current
        // API 30's Keystore answers "no key" when it could not be reached, too.
        slot.delete()
        val read = runCatching { vault.load(ref) }
        slot.current = key

        assertEquals(Result.success(true), read.map { it is VaultRead.Unavailable })
        assertEquals(RECORD, loadedText())
    }

    @Test
    fun deleteDeletesTheKey() {
        cipher.seal(byteArrayOf(1), AAD)
        cipher.delete()

        assertEquals(null, slot.current)
        assertEquals(ALIAS, cipher.alias)
    }

    private fun unreadable(open: () -> ByteArray): CipherUnreadable =
        try {
            open()
            throw AssertionError("opened")
        } catch (expected: CipherUnreadable) {
            expected
        }

    private fun unavailable(causeClass: String): VaultRead =
        VaultRead.Unavailable("stored secret cannot be decrypted for now ($causeClass)")

    private fun wrapped(
        outer: Exception,
        code: String,
    ): Exception = outer.apply { initCause(keystoreError(code)) }

    private companion object {
        const val ALIAS = "phoneagent.test"
        const val RECORD = "synthetic sign-in record"
        val AAD = "aad".toByteArray()
        val OTHER_AAD = "other".toByteArray()
    }
}
