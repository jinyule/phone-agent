package dev.phoneagent.app.model.credential

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.security.ProviderException

@RunWith(AndroidJUnit4::class)
class CredentialStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = SoftwareCipher()
    private val dir by lazy { File(temp.root, "credentials") }
    private val store by lazy { CredentialStore(dir, cipher) }
    private val ref = SecretRef("api-key/deepseek/0a1b2c3d")
    private val other = SecretRef("api-key/deepseek/ffeeddcc")

    private fun secret(credential: Credential): String? =
        runBlocking { store.secret(credential, rejected = null)?.value }

    private fun onlyFile(): File = dir.listFiles()!!.single()

    @Test
    fun storedKeysComeBackAndAreNotInTheFile() {
        store.put(ref, KEY)
        assertEquals(KEY, secret(Credential.ApiKey(ref)))
        assertEquals(KEY, runBlocking { store.secret(Credential.ApiKey(ref), rejected = SecretValue(KEY))?.value })
        assertEquals(CredentialStatus.PRESENT, store.status(ref))
        val bytes = onlyFile().readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(KEY))
        assertEquals(1.toByte(), bytes[0])
        assertEquals(1 + 12 + KEY.length + 16, bytes.size)
        assertTrue(onlyFile().name.matches(Regex("[0-9a-f]{64}\\.bin")))
        assertFalse(onlyFile().name.contains("deepseek"))
    }

    @Test
    fun noAuthenticationHasNoSecretAndSignInIsNotAvailableYet() {
        assertNull(secret(Credential.None))
        val error = assertThrows(ModelError.Auth::class.java) { secret(Credential.ChatGptPlan(ref)) }
        assertTrue(error.message!!.contains(ref.value))
    }

    @Test
    fun aMissingKeyIsAnAuthErrorNamingTheRefNotAnEmptySecret() {
        assertEquals(CredentialStatus.MISSING, store.status(ref))
        val error = assertThrows(ModelError.Auth::class.java) { secret(Credential.ApiKey(ref)) }
        assertTrue(error.message!!.contains(ref.value))
        assertTrue(error.message!!.contains("enter it again"))
    }

    @Test
    fun aLostOrReplacedKeystoreKeyReadsAsUnreadable() {
        store.put(ref, KEY)
        cipher.forget()
        assertUnreadable(ref)
        store.put(ref, KEY)
        cipher.lose()
        assertUnreadable(ref)
    }

    @Test
    fun aKeystoreThatFailsForNowReadsAsUnreadableAndKeepsTheKey() {
        store.put(ref, KEY)
        cipher.openFailure = java.security.KeyStoreException()
        assertUnreadable(ref)
        cipher.openFailure = null
        assertEquals(KEY, secret(Credential.ApiKey(ref)))
    }

    @Test
    fun aTamperedFileReadsAsUnreadable() {
        store.put(ref, KEY)
        val file = onlyFile()
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertUnreadable(ref)
    }

    @Test
    fun aFileCopiedUnderAnotherRefDoesNotOpen() {
        store.put(ref, KEY)
        store.put(other, "sk-test-other-not-a-real-key")
        val (first, second) = dir.listFiles()!!.sortedBy { it.name }
        val firstBytes = first.readBytes()
        first.writeBytes(second.readBytes())
        second.writeBytes(firstBytes)
        assertUnreadable(ref)
        assertUnreadable(other)
    }

    @Test
    fun anUnknownVersionOrATruncatedFileReadsAsUnreadable() {
        store.put(ref, KEY)
        val file = onlyFile()
        val bytes = file.readBytes()
        file.writeBytes(byteArrayOf(2) + bytes.copyOfRange(1, bytes.size))
        assertUnreadable(ref)
        file.writeBytes(bytes.copyOfRange(0, 1 + 12 + 15))
        assertUnreadable(ref)
        file.writeBytes(bytes)
        assertEquals(CredentialStatus.PRESENT, store.status(ref))
    }

    @Test
    fun putReplacesAndRemoveDeletes() {
        store.put(ref, KEY)
        store.put(ref, "sk-test-second-not-a-real-key")
        assertEquals("sk-test-second-not-a-real-key", secret(Credential.ApiKey(ref)))
        store.remove(ref)
        assertEquals(CredentialStatus.MISSING, store.status(ref))
        store.remove(ref)
    }

    @Test
    fun statusAndDecryptsOnceAndZeroesWhatItDecryptedAlsoWhenTheTestThrows() {
        val opened = mutableListOf<ByteArray>()
        val recording =
            object : SecretCipher by cipher {
                override fun open(
                    sealed: Sealed,
                    aad: ByteArray,
                ): ByteArray = cipher.open(sealed, aad).also { opened += it }
            }
        val store = CredentialStore(dir, recording)
        store.put(ref, KEY)
        val tested = store.statusAnd(ref) { it == KEY }
        val thrown = runCatching { store.statusAnd(ref) { throw TestFailed() } }.exceptionOrNull()
        assertEquals(
            listOf(CredentialStatus.PRESENT to true, true, 2, listOf(true, true)),
            listOf(tested, thrown is TestFailed, opened.size, opened.map { bytes -> bytes.all { it == 0.toByte() } }),
        )
    }

    @Test
    fun retainOnlyDeletesUnreferencedKeysAndInterruptedWrites() {
        store.put(ref, KEY)
        store.put(other, "sk-test-other-not-a-real-key")
        val otherFile = dir.listFiles()!!.map { it.name }.toSet()
        store.retainOnly(setOf(ref))
        assertEquals(CredentialStatus.PRESENT, store.status(ref))
        assertEquals(CredentialStatus.MISSING, store.status(other))
        val kept = onlyFile()
        assertTrue(kept.name in otherFile)
        File(dir, "${"a".repeat(64)}.bin.tmp").writeText("x")
        File(dir, "${kept.name}.tmp").writeText("x")
        File(dir, "unrelated.txt").writeText("x")
        store.retainOnly(setOf(ref))
        assertEquals(setOf(kept.name, "unrelated.txt"), dir.listFiles()!!.map { it.name }.toSet())
        store.retainOnly(emptySet())
        assertEquals(setOf("unrelated.txt"), dir.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun retainOnlyWithoutADirectoryDoesNothing() {
        assertTrue(store.retainOnly(emptySet()))
        assertFalse(dir.exists())
    }

    @Test
    fun storedKeysAreKeyFilesOrADirectoryThatCannotBeListed() {
        val noDirectory = storedKeysIn(dir)
        dir.mkdirs()
        File(dir, "notes.txt").writeText("not a key")
        File(dir, "${"0".repeat(64)}.bin.tmp").writeBytes(byteArrayOf(1))
        val others = storedKeysIn(dir)
        store.put(ref, KEY)
        val stored = storedKeysIn(dir)
        val notADirectory = storedKeysIn(temp.newFile("not-a-directory"))

        assertEquals(listOf(false, false, true, true), listOf(noDirectory, others, stored, notADirectory))
    }

    @Test
    fun aKeystoreThatRefusesToSealWritesNothing() {
        cipher.refuseSeal = true
        assertThrows(java.security.GeneralSecurityException::class.java) { store.put(ref, KEY) }
        assertFalse(dir.exists() && dir.listFiles()!!.isNotEmpty())
    }

    @Test
    fun aKeyThatCannotBeSealedIsZeroedToo() {
        var given: ByteArray? = null
        val failing =
            object : SecretCipher by cipher {
                override fun seal(
                    plain: ByteArray,
                    aad: ByteArray,
                ): Sealed {
                    given = plain
                    throw ProviderException("synthetic keystore failure")
                }
            }
        val stored = runCatching { CredentialStore(dir, failing).put(ref, KEY) }

        assertEquals(ProviderException::class.java, stored.exceptionOrNull()?.javaClass)
        assertEquals(List(KEY.length) { 0.toByte() }, given?.toList())
    }

    /**
     * Listing the directory fails after it has returned an entry: the keys may be there, as when it
     * cannot be listed at all, so nothing is said deleted and a first seal on API 30 makes no key.
     */
    @Test
    @Config(sdk = [30])
    fun aListingThatFailsPartWayMayHoldKeys() {
        val failing = ListingFailsPartWay()
        val slot = SoftwareSlot()
        val keys = CredentialStore(failing, KeystoreCipher(KeystoreCipher.ALIAS, slot) { storedKeysIn(failing) })

        val stored = runCatching { storedKeysIn(failing) }
        val retained = runCatching { keys.retainOnly(emptySet()) }
        val put = runCatching { keys.put(ref, KEY) }

        assertEquals(
            listOf(true, false, true, 0),
            listOf(stored.getOrNull(), retained.getOrNull(), put.exceptionOrNull() is SealingKeyMissing, slot.creates),
        )
    }

    @Test
    fun theKeyIsInNoLogOrMessage() {
        ShadowLog.clear()
        store.put(ref, KEY)
        secret(Credential.ApiKey(ref))
        cipher.forget()
        val error = assertThrows(ModelError.Auth::class.java) { secret(Credential.ApiKey(ref)) }
        val texts =
            ShadowLog.getLogs().map { "${it.msg} ${it.throwable}" } + listOfNotNull(error.message, error.toString())
        assertTrue(texts.none { KEY in it })
    }

    @Test
    fun formatRoundTripsAndRejectsWhatItCannotRead() {
        val sealed = Sealed(ByteArray(12) { it.toByte() }, ByteArray(20) { 7 })
        val decoded = CredentialFormat.decode(CredentialFormat.encode(sealed))!!
        assertArrayEquals(sealed.iv, decoded.iv)
        assertArrayEquals(sealed.ciphertext, decoded.ciphertext)
        assertNull(CredentialFormat.decode(ByteArray(0)))
        assertNull(CredentialFormat.decode(ByteArray(1 + 12 + 16) { 3 }))
        assertThrows(
            IllegalArgumentException::class.java,
        ) { CredentialFormat.encode(Sealed(ByteArray(11), ByteArray(16))) }
    }

    private fun assertUnreadable(of: SecretRef) {
        assertEquals(CredentialStatus.UNREADABLE, store.status(of))
        val error = assertThrows(ModelError.Auth::class.java) { secret(Credential.ApiKey(of)) }
        assertTrue(error.message!!.contains("cannot be read"))
        assertFalse(error.message!!.contains(KEY))
    }

    private companion object {
        const val KEY = "sk-test-not-a-real-key"
    }

    /** What the test given to [CredentialStore.statusAnd] throws. */
    private class TestFailed : RuntimeException()
}
