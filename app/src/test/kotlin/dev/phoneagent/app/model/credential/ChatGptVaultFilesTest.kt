package dev.phoneagent.app.model.credential

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.ResetResult
import dev.phoneagent.app.model.SettingsState
import dev.phoneagent.app.model.settings.ModelSettings
import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.core.model.SecretRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyStoreException
import java.security.ProviderException

@RunWith(AndroidJUnit4::class)
class ChatGptVaultFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = SoftwareCipher()
    private val noBackup by lazy { temp.newFolder("no_backup") }
    private val dir by lazy { File(noBackup, "chatgpt") }
    private val vault by lazy { ChatGptVaultFiles(dir, cipher) }
    private val ref = SecretRef("chatgpt-1")
    private val other = SecretRef("chatgpt-2")

    private fun record(text: String = RECORD): ByteArray = text.toByteArray(Charsets.UTF_8)

    // Asserted before use, so a wrong outcome fails an assertion rather than a cast or a call.
    private fun recordIn(read: VaultRead): ByteArray {
        assertTrue("$read", read is VaultRead.Record)
        return (read as VaultRead.Record).bytes
    }

    private fun loaded(
        of: SecretRef = ref,
        from: ChatGptVaultFiles = vault,
    ): String = String(recordIn(from.load(of)), Charsets.UTF_8)

    private fun stored(
        of: SecretRef,
        bytes: ByteArray,
    ): Result<Unit> = runCatching { vault.store(of, bytes) }

    private fun fileOf(of: SecretRef): File = File(dir, of.value.toByteArray(Charsets.UTF_8).toHex() + ".bin")

    @Test
    fun aStoredRecordComesBackAndIsNotInTheFile() {
        vault.store(ref, record())

        assertEquals(RECORD, loaded())
        val file = dir.listFiles()!!.single()
        assertEquals(File(noBackup, "chatgpt/636861746770742d31.bin"), file)
        val bytes = file.readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(RECORD))
        assertEquals(1.toByte(), bytes[0])
        assertEquals(1 + 12 + RECORD.length + 16, bytes.size)
    }

    @Test
    fun recordsLiveInNoBackupApartFromTheApiKeys() {
        assertEquals(File(noBackup, "chatgpt"), chatGptVaultDir(noBackup))
        assertEquals(File(noBackup, "credentials"), credentialsDir(noBackup))
    }

    @Test
    fun theApiKeysCleanupNeverTouchesARecord() {
        // A ref whose file name has as many hex digits as an API key file's.
        val longRef = SecretRef("chatgpt/0123456789abcdef01234567")
        val apiRef = SecretRef("api-key/test/0a1b2c3d")
        val services = ModelServices(temp.newFolder("files"), noBackup, cipher)
        vault.store(longRef, record())
        services.credentials.put(apiRef, KEY)

        services.credentials.retainOnly(emptySet())

        assertEquals(CredentialStatus.MISSING, services.credentials.status(apiRef))
        assertEquals(RECORD, loaded(longRef))
        assertTrue(
            File(noBackup, "chatgpt")
                .listFiles()!!
                .single()
                .name
                .matches(Regex("[0-9a-f]{64}\\.bin")),
        )
    }

    @Test
    fun aResetAndTheLoadsAfterItKeepEveryRecord() {
        // A ref whose file name has as many hex digits as an API key file's.
        val longRef = SecretRef("chatgpt/0123456789abcdef01234567")
        val orphan = SecretRef("api-key/test/0a1b2c3d")
        val later = SecretRef("api-key/other/1")
        val files = temp.newFolder("files")
        val settingsFile = File(files, ModelSettingsFile.NAME)
        val services = ModelServices(files, noBackup, cipher)
        vault.store(longRef, record())
        services.credentials.put(orphan, KEY)
        settingsFile.writeText("{ not json")

        val reset = runBlocking { services.reset() }
        val afterReset = vault.refs()
        settingsFile.writeText(Json.encodeToString(serializer<ModelSettings>(), SettingsFixtures.settings()))
        services.credentials.put(later, KEY)
        val reloaded = runBlocking { services.reload() }

        assertEquals(
            listOf<Any>(ResetResult(SettingsState.Ready(null, emptyMap()), emptySet()), CredentialStatus.MISSING),
            listOf(reset, services.credentials.status(orphan)),
        )
        assertTrue("$reloaded", reloaded is SettingsState.Ready && reloaded.settings != null)
        assertEquals(CredentialStatus.MISSING, services.credentials.status(later))
        assertEquals(listOf(setOf(longRef), setOf(longRef)), listOf(afterReset, vault.refs()))
        assertEquals(RECORD, loaded(longRef))
    }

    /** The ciphers of the keys and of the sign-in records, which [services] keep to themselves. */
    private fun ciphersOf(services: ModelServices): List<SecretCipher> =
        listOf(
            services.credentials.cipher,
            ReflectionHelpers.getField<ChatGptVaultFiles>(services, "chatGptVault").cipher,
        )

    @Test
    fun theAppSealsRecordsUnderAKeystoreKeyOfTheirOwn() {
        val services = ModelServices.of(ApplicationProvider.getApplicationContext())

        assertEquals(
            listOf(KeystoreCipher.ALIAS, "phoneagent.chatgpt.v1"),
            ciphersOf(services).map { (it as? KeystoreCipher)?.alias },
        )
    }

    @Test
    fun theAppTellsEachKeyWhereTheRecordsSealedWithItAre() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val services = ModelServices.of(app)
        val ciphers = ciphersOf(services)

        fun stored() = ciphers.map { (it as? KeystoreCipher)?.sealedRecords?.invoke() }

        val none = stored()
        CredentialStore(credentialsDir(app.noBackupFilesDir), cipher).put(SecretRef("api-key/one"), KEY)
        val keys = stored()
        ChatGptVaultFiles(chatGptVaultDir(app.noBackupFilesDir), cipher).store(ref, record())
        val both = stored()

        assertEquals(listOf(listOf(false, false), listOf(true, false), listOf(true, true)), listOf(none, keys, both))
    }

    @Test
    fun storedRecordsAreRecordFilesOrADirectoryThatCannotBeListed() {
        val noDirectory = storedRecordsIn(dir)
        dir.mkdirs()
        File(dir, "notes.txt").writeText("not a record")
        File(dir, fileOf(ref).name + ".tmp").writeBytes(byteArrayOf(1))
        val others = storedRecordsIn(dir)
        vault.store(ref, record())
        val stored = storedRecordsIn(dir)
        val notADirectory = storedRecordsIn(temp.newFile("not-a-directory"))

        assertEquals(listOf(false, false, true, true), listOf(noDirectory, others, stored, notADirectory))
    }

    @Test
    fun aFileCopiedUnderAnotherRefIsLost() {
        vault.store(ref, record())
        vault.store(other, record("another record"))

        fileOf(ref).copyTo(fileOf(other), overwrite = true)

        assertTrue(vault.load(other) is VaultRead.Lost)
        assertEquals(RECORD, loaded())
    }

    @Test
    fun anApiKeyFileAndARecordFileDoNotOpenAsEachOther() {
        val keys = CredentialStore(credentialsDir(noBackup), cipher)
        vault.store(ref, record())
        keys.put(ref, KEY)
        val recordFile = fileOf(ref)
        val keyFile = credentialsDir(noBackup).listFiles()!!.single()
        val recordBytes = recordFile.readBytes()

        recordFile.writeBytes(keyFile.readBytes())
        keyFile.writeBytes(recordBytes)

        assertTrue(vault.load(ref) is VaultRead.Lost)
        assertEquals(CredentialStatus.UNREADABLE, keys.status(ref))
    }

    @Test
    fun aRecordUpToTheLimitIsStoredAndALargerOneIsNotAndIsWiped() {
        val largest = ByteArray(MAX_RECORD_BYTES) { 'a'.code.toByte() }
        assertEquals(Result.success(Unit), stored(ref, largest.copyOf()))
        assertArrayEquals(largest, recordIn(vault.load(ref)))

        val larger = ByteArray(MAX_RECORD_BYTES + 1) { 'b'.code.toByte() }
        assertThrows(IllegalArgumentException::class.java) { vault.store(ref, larger) }

        assertTrue(larger.all { it == 0.toByte() })
        assertArrayEquals(largest, recordIn(vault.load(ref)))
    }

    @Test
    fun aFileLongerThanARecordCanBeIsLostUnopened() {
        vault.store(ref, record())
        val longest = 1 + 12 + MAX_RECORD_BYTES + 16
        fileOf(ref).writeBytes(byteArrayOf(1) + ByteArray(longest))

        assertEquals(VaultRead.Lost("bad format"), vault.load(ref))
        assertTrue(fileOf(ref).exists())
    }

    @Test
    fun aHugeFileIsLostWithoutReadingIt() {
        vault.store(ref, record())
        // Sparse: 3 GiB that take no space, more than one array can hold.
        RandomAccessFile(fileOf(ref), "rw").use { it.setLength(3L shl 30) }

        assertEquals(Result.success(VaultRead.Lost("bad format")), runCatching { vault.load(ref) })
    }

    @Test
    fun anUnknownVersionATruncatedFileAndATamperedOneAreLost() {
        vault.store(ref, record())
        val bytes = fileOf(ref).readBytes()

        fileOf(ref).writeBytes(byteArrayOf(2) + bytes.copyOfRange(1, bytes.size))
        assertEquals(VaultRead.Lost("bad format"), vault.load(ref))

        fileOf(ref).writeBytes(bytes.copyOf(1 + 12 + 15))
        assertEquals(VaultRead.Lost("bad format"), vault.load(ref))

        fileOf(ref).writeBytes(bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
        val tampered = vault.load(ref)
        assertTrue("$tampered", tampered is VaultRead.Lost)
        assertTrue("$tampered", (tampered as VaultRead.Lost).reason!!.contains("AEADBadTagException"))
    }

    @Test
    fun aKeystoreKeyGoneOrReplacedIsLostAndTheFileStays() {
        vault.store(ref, record())
        cipher.forget()
        assertTrue(vault.load(ref) is VaultRead.Lost)

        vault.store(ref, record())
        cipher.lose()
        assertTrue(vault.load(ref) is VaultRead.Lost)
        assertTrue(fileOf(ref).exists())
    }

    @Test
    fun aKeystoreFailingForNowIsUnavailableAndTheRecordOpensLater() {
        vault.store(ref, record())
        cipher.openFailure = KeyStoreException()

        val read = vault.load(ref)

        assertTrue("$read", read is VaultRead.Unavailable)
        assertTrue("$read", (read as VaultRead.Unavailable).reason!!.contains("KeyStoreException"))
        cipher.openFailure = null
        assertEquals(RECORD, loaded())
    }

    @Test
    fun aFileThatCannotBeReadNowIsUnavailableAndStays() {
        vault.store(ref, record())
        val file = fileOf(ref)
        assertTrue(file.setReadable(false))
        try {
            assertTrue(vault.load(ref) is VaultRead.Unavailable)
        } finally {
            file.setReadable(true)
        }
        assertEquals(RECORD, loaded())
    }

    @Test
    fun nothingStoredIsMissingAndRemovingNothingDoesNothing() {
        assertEquals(VaultRead.Missing, vault.load(ref))
        assertEquals(emptySet<SecretRef>(), vault.refs())
        vault.remove(ref)

        vault.store(other, record())
        assertEquals(VaultRead.Missing, vault.load(ref))
        vault.remove(ref)
        assertEquals(RECORD, loaded(other))
    }

    @Test
    fun removeDeletesTheRecordAndThrowsWhenTheFileStays() {
        vault.store(ref, record())
        vault.remove(ref)
        assertEquals(VaultRead.Missing, vault.load(ref))

        vault.store(ref, record())
        assertTrue(dir.setWritable(false))
        val error =
            try {
                assertThrows(IOException::class.java) { vault.remove(ref) }
            } finally {
                dir.setWritable(true)
            }

        assertTrue(error.message!!.contains(ref.value))
        assertEquals(RECORD, loaded())
    }

    @Test
    fun aRecordInADirectoryThatCannotBeSearchedIsNotReportedDeleted() {
        vault.store(ref, record())
        val path = dir.toPath()
        val before = Files.getPosixFilePermissions(path)
        Files.setPosixFilePermissions(path, emptySet())
        val removed =
            try {
                runCatching { vault.remove(ref) }
            } finally {
                Files.setPosixFilePermissions(path, before)
            }

        assertTrue("$removed", removed.exceptionOrNull() is IOException)
        assertTrue("$removed", removed.exceptionOrNull()!!.message!!.contains(ref.value))
        assertEquals(RECORD, loaded())
    }

    @Test
    fun aKeystoreThatDoesNotSealKeepsTheOldRecordAndWipesTheNewOne() {
        vault.store(ref, record())

        cipher.refuseSeal = true
        val refused = record("a newer record")
        val error = assertThrows(IOException::class.java) { vault.store(ref, refused) }
        assertTrue(error.message!!, error.message!!.contains("java.security.GeneralSecurityException"))
        assertTrue(refused.all { it == 0.toByte() })

        cipher.refuseSeal = false
        cipher.sealFailure = ProviderException("keystore failed")
        val failed = record("a newer record")
        val unchecked = assertThrows(IOException::class.java) { vault.store(ref, failed) }
        assertTrue(unchecked.message!!, unchecked.message!!.contains("java.security.ProviderException"))
        assertTrue(failed.all { it == 0.toByte() })

        for (message in listOf(error.message!!, unchecked.message!!)) {
            assertTrue(message, message.contains(ref.value))
            assertFalse(message, message.contains("newer record"))
        }
        assertEquals(RECORD, loaded())
        assertEquals(setOf(fileOf(ref).name), dir.list()!!.toSet())
    }

    @Test
    fun aRecordThatCannotBeWrittenIsWipedAndTheOldOneStays() {
        vault.store(ref, record())
        val newer = record("a newer record")
        assertTrue(dir.setWritable(false))
        val written =
            try {
                runCatching { vault.store(ref, newer) }
            } finally {
                dir.setWritable(true)
            }

        assertTrue("$written", written.exceptionOrNull() is IOException)
        assertTrue(newer.all { it == 0.toByte() })
        assertEquals(RECORD, loaded())
    }

    @Test
    fun theRecordGivenToStoreIsWipedOnceItIsSealed() {
        val given = mutableListOf<ByteArray>()
        val watching =
            object : SecretCipher by cipher {
                override fun seal(
                    plain: ByteArray,
                    aad: ByteArray,
                ): Sealed = cipher.seal(plain, aad).also { given += plain }
            }
        val bytes = record()

        ChatGptVaultFiles(dir, watching).store(ref, bytes)

        assertTrue(given.single().all { it == 0.toByte() })
        assertTrue(bytes.all { it == 0.toByte() })
        assertEquals(RECORD, loaded())
    }

    @Test
    fun refsListEveryRecordFileReadableOrNotAndNothingElse() {
        vault.store(ref, record())
        vault.store(other, record())
        val lost = SecretRef("chatgpt-3")
        vault.store(lost, record())
        fileOf(lost).writeBytes(byteArrayOf(9))
        // A temporary file, no suffix, odd length, not hex, upper case, not UTF-8, blank, empty.
        val others =
            listOf("636861746770742d34.bin.tmp", "6162", "616.bin", "zz.bin", "4A.bin", "ff.bin", "20.bin", ".bin")
        for (name in others) {
            File(dir, name).writeBytes(byteArrayOf(1))
        }

        assertEquals(Result.success(setOf(ref, other, lost)), runCatching { vault.refs() })
    }

    @Test
    fun aDirectoryThatCannotBeListedIsAFailureNotAnEmptyVault() {
        vault.store(ref, record())
        val path = dir.toPath()
        val before = Files.getPosixFilePermissions(path)
        // Records can still be opened by name, but the directory cannot be listed.
        Files.setPosixFilePermissions(path, setOf(PosixFilePermission.OWNER_EXECUTE))
        val listed =
            try {
                runCatching { vault.refs() }
            } finally {
                Files.setPosixFilePermissions(path, before)
            }

        assertTrue("$listed", listed.exceptionOrNull() is IOException)
        assertEquals(setOf(ref), vault.refs())
    }

    @Test
    fun aRefTooLongForAFileNameIsRefused() {
        val longest = SecretRef("c".repeat(100))
        assertEquals(Result.success(Unit), stored(longest, record()))
        assertEquals(RECORD, loaded(longest))

        val tooLong = SecretRef("c".repeat(101))
        assertThrows(IllegalArgumentException::class.java) { vault.load(tooLong) }
        assertThrows(IllegalArgumentException::class.java) { vault.store(tooLong, record()) }
    }

    @Test
    fun theRefLimitCountsUtf8Bytes() {
        // Three bytes each in UTF-8, one UTF-16 unit each.
        val longest = SecretRef(WIDE.repeat(33))
        assertEquals(Result.success(Unit), stored(longest, record()))
        assertEquals(RECORD, loaded(longest))

        val tooLong = SecretRef(WIDE.repeat(34))
        assertEquals(IllegalArgumentException::class.java, stored(tooLong, record()).exceptionOrNull()?.javaClass)
    }

    @Test
    fun aRefThatIsNotWellFormedTextIsRefused() {
        // An unpaired surrogate; a lenient encoder writes it as '?', the same bytes as this one.
        val lookalike = SecretRef("synthetic-?")
        val unpaired = SecretRef("synthetic-" + Char(0xD800))
        vault.store(lookalike, record())

        assertEquals(
            IllegalArgumentException::class.java,
            runCatching { vault.load(unpaired) }.exceptionOrNull()?.javaClass,
        )
        assertEquals(
            IllegalArgumentException::class.java,
            stored(unpaired, record("other")).exceptionOrNull()?.javaClass,
        )
        assertEquals(RECORD, loaded(lookalike))
    }

    @Test
    fun aFileNamedForARefTooLongIsNoRecord() {
        vault.store(ref, record())
        File(dir, "61".repeat(101) + ".bin").writeBytes(byteArrayOf(1))
        File(dir, "61".repeat(100) + ".bin").writeBytes(byteArrayOf(1))

        assertEquals(Result.success(setOf(ref, SecretRef("a".repeat(100)))), runCatching { vault.refs() })
    }
}

private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

private const val RECORD = "{\"synthetic\":\"sign-in record\"}"
private const val KEY = "sk-test-not-a-real-key"

// A CJK character: three UTF-8 bytes.
private const val WIDE = "账"
