package dev.phoneagent.app.debug

import dev.phoneagent.app.model.settings.ModelSettingsFile
import dev.phoneagent.app.model.settings.RoleBinding
import dev.phoneagent.app.model.settings.SettingsFixtures
import dev.phoneagent.app.model.setup.SetupOutcome
import dev.phoneagent.core.agent.RetryInterceptor
import dev.phoneagent.core.ids.ModelId
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelRole
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.openai.ResponsesQuirks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** The retry count the debug model configuration saves for the app's tasks. */
class DebugRetriesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val file by lazy { File(temp.root, "debug/retries") }
    private val retries by lazy { DebugRetries(file) }

    @Test
    fun nothingSavedIsTheProductsDefault() {
        assertNull(retries.read())
    }

    @Test
    fun aSavedCountReadsBackWithItsSettingsAndNoneDeletesIt() {
        retries.write(SavedCount(0, FINGERPRINT))
        assertEquals(SavedCount(0, FINGERPRINT), retries.read())
        assertEquals("0 $FINGERPRINT", file.readText())
        retries.write(SavedCount(PRODUCT, OTHER_FINGERPRINT))
        assertEquals(SavedCount(PRODUCT, OTHER_FINGERPRINT), retries.read())
        retries.write(null)
        assertFalse(file.exists())
        assertNull(retries.read())
        retries.write(null)
        assertNull(retries.read())
    }

    @Test
    fun onlyCountsFromNoneToTheProductsAreSavedAndOnlyWithAFingerprint() {
        assertThrows(IllegalArgumentException::class.java) { SavedCount(-1, FINGERPRINT) }
        assertThrows(IllegalArgumentException::class.java) { SavedCount(PRODUCT + 1, FINGERPRINT) }
        val fp = FINGERPRINT
        val notFingerprints = listOf("", fp.uppercase(), fp.drop(1), fp + "0", "g" + fp.drop(1))
        for (settings in notFingerprints) {
            assertThrows(settings, IllegalArgumentException::class.java) { SavedCount(0, settings) }
        }
    }

    @Test
    fun aFileThatHoldsNoCountWithItsSettingsFailsLoudly() {
        checkNotNull(file.parentFile).mkdirs()
        val fp = FINGERPRINT
        val texts =
            listOf("", "zero", "6", "-1", "1 ", "0", "6 $fp", "-1 $fp", "01 $fp", "+1 $fp", "0  $fp", "0 $fp ") +
                listOf("0 ${fp.uppercase()}", "0 ${fp.drop(1)}", "0 $fp 1", " 0 $fp", "0\n$fp")
        for (text in texts) {
            file.writeText(text)
            val failure = assertThrows(text, IllegalStateException::class.java) { retries.read() }
            assertEquals("retries holds no retry count in 0..5", failure.message)
        }
    }

    @Test
    fun aFingerprintIsOfTheWholeSettings() {
        val settings = SettingsFixtures.settings()
        val encoded = ModelSettingsFile.encode(settings).toByteArray(Charsets.UTF_8)
        val expected =
            BigInteger(1, MessageDigest.getInstance("SHA-256").digest(encoded))
                .toString(HEX)
                .padStart(FINGERPRINT_DIGITS, '0')
        assertEquals(expected, fingerprintOf(settings))
        assertEquals(FINGERPRINT, fingerprintOf(settings))
        assertTrue(FINGERPRINT, Regex("[0-9a-f]{64}").matches(FINGERPRINT))
        val provider = settings.providers.single()
        val profile = provider.profile
        val elsewhere = provider.copy(profile = profile.copy(baseUrl = "https://example.com/v1"))
        val headed = provider.copy(profile = profile.copy(headers = mapOf("X-Case" to "1")))
        val rekeyed =
            provider.copy(
                profile = profile.copy(credential = Credential.ApiKey(SecretRef("api-key/deepseek/11223344"))),
            )
        val rewired =
            provider.copy(
                wire = checkNotNull(provider.wire).copy(responses = ResponsesQuirks(includeEncryptedReasoning = false)),
            )
        val resized =
            provider.copy(
                models =
                    provider.models.map {
                        it.copy(capabilities = it.capabilities.copy(contextTokens = OTHER_CONTEXT_TOKENS))
                    },
            )
        val seeing =
            provider.copy(
                models =
                    provider.models.map {
                        it.copy(capabilities = it.capabilities.copy(vision = !it.capabilities.vision))
                    },
            )
        val others =
            listOf(
                settings.copy(roles = mapOf(ModelRole.MAIN to RoleBinding(profile.id, ModelId("other-model")))),
                settings.copy(providers = listOf(elsewhere)),
                settings.copy(providers = listOf(headed)),
                settings.copy(providers = listOf(rekeyed)),
                settings.copy(providers = listOf(rewired)),
                settings.copy(providers = listOf(resized)),
                settings.copy(providers = listOf(seeing)),
            )
        assertEquals(others.size, others.map(::fingerprintOf).toSet().size)
        assertTrue(others.none { fingerprintOf(it) == FINGERPRINT })
        assertEquals(FINGERPRINT, fingerprintOf(settings.copy(providers = settings.providers.toList())))
    }

    @Test
    fun aTaskTakesTheCountOnlyWithTheSettingsItWasSavedWith() {
        retries.write(SavedCount(1, FINGERPRINT))
        val with = runBlocking { retries.withCount({ "models" }) { SettingsFixtures.settings() } }
        assertEquals("models" to 1, with)
        val other = SettingsFixtures.settings(providers = listOf(SettingsFixtures.provider(SettingsFixtures.local)))
        val without = runBlocking { retries.withCount({ "models" }) { other } }
        assertEquals("models" to null, without)
    }

    @Test
    fun aCountThatIsThereButCannotBeReadIsNotTakenForNone() {
        checkNotNull(file.parentFile).mkdirs()
        SettingsFixtures.unreadable(file, "0")
        try {
            assertThrows(IOException::class.java) { retries.read() }
        } finally {
            check(file.setReadable(true, true))
        }
        assertTrue(file.delete())
        SettingsFixtures.directoryAt(file)
        assertThrows(IOException::class.java) { retries.read() }
    }

    @Test
    fun aDeleteThatIsRefusedFails() {
        checkNotNull(file.parentFile).mkdirs()
        SettingsFixtures.directoryAt(file)
        File(file, "kept").writeText("")
        assertThrows(IOException::class.java) { retries.write(null) }
        assertTrue(file.isDirectory)
    }

    @Test
    fun aRequestLeavesTheCountThatGoesWithTheSettingsItLeft() {
        retries.write(SavedCount(0, OTHER_FINGERPRINT))
        val left =
            listOf(
                Triple(false, NOT_SAVED, COUNT),
                Triple(false, SAVED, COUNT),
                Triple(false, NOT_SAVED, null),
                Triple(true, NOT_SAVED, OTHER),
                Triple(true, SAVED, OTHER),
                Triple(false, SAVED, null),
            ).map { (reset, outcome, count) ->
                runBlocking { retries.replace(reset, count) { outcome } }
                retries.read()
            }
        val saved =
            listOf(
                SavedCount(0, OTHER_FINGERPRINT),
                SavedCount(COUNT, FINGERPRINT),
                SavedCount(COUNT, FINGERPRINT),
                null,
                SavedCount(OTHER, FINGERPRINT),
                null,
            )
        assertEquals(saved, left)
    }

    @Test
    fun aRequestThatFailsHalfwayLeavesAMarkUntilARequestSavesOrAResetEnds() {
        retries.write(SavedCount(1, OTHER_FINGERPRINT))
        runBlocking {
            retries.replace(reset = false, retries = 2) {
                assertTrue(retries.marked())
                assertThrows(IllegalStateException::class.java) { retries.read() }
                NOT_SAVED
            }
        }
        assertEquals(SavedCount(1, OTHER_FINGERPRINT) to false, retries.read() to retries.marked())
        assertThrows(IOException::class.java) {
            runBlocking { retries.replace(reset = false, retries = 2) { throw IOException("refused") } }
        }
        assertTrue(retries.marked())
        assertThrows(IllegalStateException::class.java) { retries.read() }
        runBlocking { retries.replace(reset = false, retries = 2) { NOT_SAVED } }
        assertTrue(retries.marked())
        runBlocking { retries.replace(reset = false, retries = 2) { SAVED } }
        assertEquals(SavedCount(2, FINGERPRINT), retries.read())

        file.writeText("zero")
        runBlocking { retries.replace(reset = false, retries = 2) { NOT_SAVED } }
        assertTrue(retries.marked())
        runBlocking { retries.replace(reset = true, retries = COUNT) { NOT_SAVED } }
        assertEquals(null to false, retries.read() to retries.marked())
    }

    @Test
    fun aTaskOnTheSameFileWaitsWhileARequestRuns() {
        retries.write(SavedCount(1, OTHER_FINGERPRINT))
        runBlocking {
            val inside = CompletableDeferred<Unit>()
            val letGo = CompletableDeferred<Unit>()
            launch {
                retries.replace(reset = false, retries = COUNT) {
                    inside.complete(Unit)
                    letGo.await()
                    SAVED
                }
            }
            withTimeout(WAIT_MS) { inside.await() }
            val modelsRead = AtomicBoolean(false)
            supervisorScope {
                // A task that read the file now would see the mark and be refused: that ends it early too.
                val task =
                    async {
                        DebugRetries(File(file.path)).withCount({
                            modelsRead.set(true)
                            "models"
                        }) { SettingsFixtures.settings() }
                    }
                withTimeoutOrNull(EARLY_MS) { task.join() }
                val early = task.isCompleted
                val readEarly = modelsRead.get()
                letGo.complete(Unit)
                assertFalse("a task read the count while a request ran", early)
                assertFalse("a task read the models while a request ran", readEarly)
                assertEquals("models" to COUNT, withTimeout(WAIT_MS) { task.await() })
                assertTrue(modelsRead.get())
            }
        }
    }

    private companion object {
        const val PRODUCT = RetryInterceptor.DEFAULT_MAX_RETRIES
        const val COUNT = 3
        const val OTHER = 2
        const val WAIT_MS = 10_000L
        const val EARLY_MS = 300L
        const val HEX = 16
        const val FINGERPRINT_DIGITS = 64
        const val OTHER_CONTEXT_TOKENS = 128_000
        val NOT_SAVED: SetupOutcome = SetupOutcome.SettingsBroken
        val SAVED: SetupOutcome = SetupOutcome.Saved(SettingsFixtures.settings(), emptyList())
        val FINGERPRINT = fingerprintOf(SettingsFixtures.settings())
        val OTHER_FINGERPRINT = "0".repeat(64)
    }
}
