package dev.phoneagent.app.model.credential

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.core.model.SecretRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.SecretKey

@RunWith(AndroidJUnit4::class)
class KeystoreCipherTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val slot = SoftwareSlot()
    private val cipher = KeystoreCipher(ALIAS, slot) { storedRecordsIn(dir) }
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
    fun twoFirstSealsUnderOneAliasMakeOneKeyAndBothOpen() {
        val sealers = ConcurrentHashMap.newKeySet<Thread>()
        val creating = ConcurrentHashMap.newKeySet<Thread>()
        val done = ConcurrentHashMap.newKeySet<Thread>()
        // Both seals have looked the key up and found none before either goes on.
        val bothLookedUp = CyclicBarrier(2)
        val lookups = AtomicInteger()
        slot.afterLookup = { if (lookups.incrementAndGet() <= 2) bothLookedUp.await(WAIT_SECONDS, TimeUnit.SECONDS) }
        // A key is made only once the other seal waits for the lock, makes a key too, or is done:
        // without the lock, both seals make one.
        slot.beforeCreate = {
            creating += Thread.currentThread()
            awaitOthers(sealers) { it.state == Thread.State.BLOCKED || it in creating || it in done }
        }
        val another = KeystoreCipher(ALIAS, slot) { storedRecordsIn(dir) }
        val pool = Executors.newFixedThreadPool(2)
        val sealed =
            try {
                listOf(cipher, another)
                    .mapIndexed { i, sealer ->
                        pool.submit<Sealed> {
                            sealers += Thread.currentThread()
                            try {
                                sealer.seal(byteArrayOf(i.toByte()), AAD)
                            } finally {
                                done += Thread.currentThread()
                            }
                        }
                    }.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
        slot.afterLookup = {}
        slot.beforeCreate = {}

        assertEquals(1, slot.creates)
        assertEquals(
            listOf(listOf<Byte>(0), listOf<Byte>(1)),
            sealed.map { runCatching { cipher.open(it, AAD).toList() }.getOrNull() },
        )
    }

    /** Returns once every thread in [threads] but this one is [stopped]. */
    private fun awaitOthers(
        threads: Set<Thread>,
        stopped: (Thread) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!threads.all { it === Thread.currentThread() || stopped(it) }) {
            check(System.nanoTime() < deadline) { "the other seal never stopped" }
            Thread.onSpinWait()
        }
    }

    @Test
    fun aKeystoreServiceThatIsNotRunningLeavesTheRecordForLater() {
        val read = readDuringLookupFailure(IllegalStateException("Could not connect to Keystore service"))

        assertEquals(Result.success(unavailable("java.lang.IllegalStateException")), read)
    }

    @Test
    @Config(sdk = [30, 33, 36])
    fun aMissingServiceIsRecognizedOnlyWhereThatApiFailsOnIt() {
        val frames =
            listOf(
                KEYSTORE1 to "contains",
                KEYSTORE1 to "delete2",
                KEYSTORE1 to "begin",
                KEYSTORE1 to "generateKeyInternal",
                KEYSTORE1 to "get",
                KEYSTORE2 to "getService",
                KEYSTORE2 to "getKeyEntry",
            )
        val expected =
            when (Build.VERSION.SDK_INT) {
                Build.VERSION_CODES.R -> {
                    setOf(
                        "contains",
                        "delete2",
                        "begin",
                    ).map { "$KEYSTORE1.$it" }.toSet()
                }

                Build.VERSION_CODES.TIRAMISU -> {
                    setOf("$KEYSTORE2.getService")
                }

                else -> {
                    emptySet()
                }
            }

        val unavailable =
            frames.associate { (className, method) ->
                val npe = frameworkNullPointer(className, method)
                val read = readDuringLookupFailure(npe)
                "$className.$method" to (if (read.exceptionOrNull() === npe) "thrown" else "${read.getOrNull()}")
            }

        val forNow = "${unavailable("java.lang.NullPointerException")}"
        assertEquals(
            frames.associate { (className, method) ->
                "$className.$method".let { it to if (it in expected) forNow else "thrown" }
            },
            unavailable,
        )
    }

    @Test
    @Config(sdk = [30, 33])
    fun aNullPointerOfAnyoneElseIsNoMissingServiceAndPassesOn() {
        val bug = NullPointerException("synthetic bug")
        val read = readDuringLookupFailure(bug)
        val newer = "newer".toByteArray()
        slot.lookupFailure = bug
        val stored = runCatching { vault.store(ref, newer) }
        slot.lookupFailure = null

        assertSame(bug, read.exceptionOrNull())
        assertSame(bug, stored.exceptionOrNull())
        assertTrue(newer.all { it == 0.toByte() })
        assertEquals(RECORD, loadedText())
    }

    @Test
    @Config(sdk = [30, 33, 36])
    fun aServiceThatIsNotRunningFailsASealAsAKeystoreFailureAndKeepsTheOldRecord() {
        store()
        val newer = "newer".toByteArray()
        slot.lookupFailure = serviceNotRunning("contains")
        val stored = runCatching { vault.store(ref, newer) }
        slot.lookupFailure = null
        // A first seal, which creates the key.
        val fresh = SoftwareSlot().apply { beforeCreate = { throw serviceNotRunning("delete2") } }
        val created = runCatching { KeystoreCipher(ALIAS, fresh, NO_RECORDS).seal(byteArrayOf(1), AAD) }

        assertEquals(IOException::class.java, stored.exceptionOrNull()?.javaClass)
        assertTrue(newer.all { it == 0.toByte() })
        assertEquals(RECORD, loadedText())
        assertEquals(ProviderException::class.java, created.exceptionOrNull()?.javaClass)
        assertEquals(0, fresh.creates)
    }

    /** What this API version throws for a Keystore service that is not running, at [keystore1Call] on API 30. */
    private fun serviceNotRunning(keystore1Call: String): RuntimeException =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> {
                IllegalStateException("Could not connect to Keystore service")
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                frameworkNullPointer(KEYSTORE2, "getService")
            }

            else -> {
                frameworkNullPointer(KEYSTORE1, keystore1Call)
            }
        }

    /** A NullPointerException thrown in [className].[method], as the framework throws one. */
    private fun frameworkNullPointer(
        className: String,
        method: String,
    ): NullPointerException =
        NullPointerException("synthetic null service").apply {
            stackTrace = arrayOf(StackTraceElement(className, method, "Synthetic.java", 1)) + stackTrace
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

    /**
     * API 30's Keystore also answers "no key" when it could not reach the key. A seal then must not
     * make a new one while records sealed with the old one are stored: making one replaces the key,
     * and those records would never open again.
     */
    @Test
    @Config(sdk = [30])
    fun onApi30ASealMakesNoKeyWhileRecordsAreStoredAndTheirKeyReadsAsMissing() {
        store()
        val key = slot.current
        val newer = "newer".toByteArray()
        slot.current = null
        val sealed = runCatching { cipher.seal(byteArrayOf(1), AAD) }
        val stored = runCatching { vault.store(ref, newer) }
        slot.current = key

        assertEquals(ProviderException::class.java, sealed.exceptionOrNull()?.javaClass)
        assertEquals(IOException::class.java, stored.exceptionOrNull()?.javaClass)
        assertEquals(1, slot.creates)
        assertTrue(newer.all { it == 0.toByte() })
        assertEquals(RECORD, loadedText())
    }

    /** The same for the API keys, which are sealed under a key of their own. */
    @Test
    @Config(sdk = [30])
    fun onApi30AnApiKeyIsNotStoredWhileOthersAreAndTheirKeyReadsAsMissing() {
        val keysDir = temp.newFolder("keys")
        val keys = CredentialStore(keysDir, KeystoreCipher(ALIAS, slot) { storedKeysIn(keysDir) })
        val first = SecretRef("api-key/one")
        keys.put(first, "sk-test-not-a-real-key-1")
        val key = slot.current
        slot.current = null
        val stored = runCatching { keys.put(SecretRef("api-key/two"), "sk-test-not-a-real-key-2") }
        slot.current = key

        assertEquals(ProviderException::class.java, stored.exceptionOrNull()?.javaClass)
        assertEquals(1, slot.creates)
        assertEquals(CredentialStatus.PRESENT, keys.status(first))
    }

    /** With nothing sealed yet, the first seal makes the key on API 30 too. */
    @Test
    @Config(sdk = [30])
    fun onApi30TheFirstSealMakesTheKeyWhenNoRecordIsStored() {
        val stored = runCatching { store() }

        assertEquals(Result.success(Unit), stored)
        assertEquals(RECORD, loadedText())
        assertEquals(1, slot.creates)
    }

    /** A key that is there is used, records or not, and the records are not even looked for. */
    @Test
    @Config(sdk = [30, 36])
    fun aKeyThatIsThereIsUsedWithoutLookingForRecords() {
        store()
        var asked = 0
        val sealed =
            KeystoreCipher(ALIAS, slot) {
                asked++
                true
            }.seal(byteArrayOf(2), AAD)

        assertEquals(listOf<Byte>(2), cipher.open(sealed, AAD).toList())
        assertEquals(listOf(1, 0), listOf(slot.creates, asked))
    }

    /**
     * From API 31 the Keystore reports only a key that is not there as missing: its records can
     * never open again, and a seal makes a new key so that new secrets can be stored.
     */
    @Test
    @Config(sdk = [32, 36])
    fun fromApi31AMissingKeyIsMadeAgainThoughRecordsAreStored() {
        store()
        slot.delete()
        val newer = "newer"

        val stored = runCatching { vault.store(ref, newer.toByteArray()) }

        assertEquals(Result.success(Unit), stored)
        assertEquals(2, slot.creates)
        assertEquals(newer, loadedText())
    }

    /**
     * API 31 is the first on which a missing key is gone for good: a record whose key is missing is
     * lost, and a seal makes a new key though records are stored. Robolectric has no API 31, so the
     * reported API is 31 only while the record is read and stored.
     */
    @Test
    @Config(sdk = [32])
    fun onApi31AMissingKeyIsGoneForGood() {
        store()
        slot.delete()
        val newer = "newer"
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.S)
        val outcome =
            try {
                listOf(
                    runCatching { vault.load(ref) is VaultRead.Lost },
                    runCatching { vault.store(ref, newer.toByteArray()) },
                )
            } finally {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
            }

        assertEquals(listOf(Result.success(true), Result.success(Unit)), outcome)
        assertEquals(2, slot.creates)
        assertEquals(newer, loadedText())
    }

    /**
     * A first record is sealed but not written yet when another store finds its key missing, as API
     * 30 reports a lookup that failed, and no record stored. That store waits for the first record
     * to be written, then makes no key: the first record still opens.
     */
    @Test(timeout = TOTAL_MILLIS)
    @Config(sdk = [30])
    fun aStoreWaitsForARecordSealedEarlierToBeWrittenBeforeItLooksForRecords() {
        val missing = AtomicBoolean(false)
        val misreading =
            object : KeySlot by slot {
                override fun key(): SecretKey? = if (missing.get()) null else slot.key()
            }
        val firstSealed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstCipher = KeystoreCipher(ALIAS, misreading) { storedRecordsIn(dir) }
        val pausing =
            object : SecretCipher by firstCipher {
                override fun seal(
                    plain: ByteArray,
                    aad: ByteArray,
                ): Sealed =
                    firstCipher.seal(plain, aad).also {
                        firstSealed.countDown()
                        check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the first store was never let go" }
                    }
            }
        val second = ChatGptVaultFiles(dir, KeystoreCipher(ALIAS, misreading) { storedRecordsIn(dir) })
        val secondThread = AtomicReference<Thread>()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first =
                pool.submit {
                    ChatGptVaultFiles(dir, pausing).store(ref, RECORD.toByteArray(Charsets.UTF_8))
                }
            check(firstSealed.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the first record was never sealed" }
            missing.set(true)
            val stored =
                pool.submit<Result<Unit>> {
                    secondThread.set(Thread.currentThread())
                    runCatching { second.store(SecretRef("chatgpt-2"), "second".toByteArray()) }
                }
            // Done, or waiting in the vault for a lock: the one the first store holds.
            awaitUntil("the second store neither ended nor waited") {
                stored.isDone || isBlockedInTheVault(secondThread.get())
            }
            release.countDown()
            first.get(WAIT_SECONDS, TimeUnit.SECONDS)
            val secondOutcome = stored.get(WAIT_SECONDS, TimeUnit.SECONDS)
            missing.set(false)

            assertEquals(
                listOf<Any?>(1, true, IOException::class.java),
                listOf(slot.creates, vault.load(ref) is VaultRead.Record, secondOutcome.exceptionOrNull()?.javaClass),
            )
        } finally {
            release.countDown()
            pool.shutdownNow()
            check(pool.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)) { "a store never ended" }
        }
    }

    /** Whether [thread] waits for a lock in [ChatGptVaultFiles] itself, not in what it calls. */
    private fun isBlockedInTheVault(thread: Thread?): Boolean =
        thread?.state == Thread.State.BLOCKED &&
            thread.stackTrace.firstOrNull()?.className == ChatGptVaultFiles::class.java.name

    /** Returns once [condition] holds. */
    private fun awaitUntil(
        failure: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (!condition()) {
            check(System.nanoTime() < deadline) { failure }
            Thread.onSpinWait()
        }
    }

    @Test
    fun aMissingKeyMayOnlyBeUnreachedUpToApi30() {
        val apis = listOf(Build.VERSION_CODES.R, Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2)

        assertEquals(listOf(true, false, false), apis.map(::missingKeyMayBeUnreached))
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
        const val KEYSTORE1 = "android.security.KeyStore"
        const val KEYSTORE2 = "android.security.KeyStore2"
        const val WAIT_SECONDS = 20L
        const val TOTAL_MILLIS = 120_000L
        const val RECORD = "synthetic sign-in record"
        val AAD = "aad".toByteArray()
        val OTHER_AAD = "other".toByteArray()
    }
}
