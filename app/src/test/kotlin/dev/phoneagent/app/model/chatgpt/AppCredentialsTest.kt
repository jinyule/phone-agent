package dev.phoneagent.app.model.chatgpt

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.CredentialStore
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.core.model.Credential
import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.SessionState
import dev.phoneagent.core.model.chatgpt.SignInResult
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Which store each kind of credential comes from, with a real sign-in against a local issuer. */
@RunWith(AndroidJUnit4::class)
class AppCredentialsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val pool = Executors.newFixedThreadPool(IO_THREADS) { work -> Thread(work, IO_THREAD) }
    private val io = pool.asCoroutineDispatcher()
    private val cipher = SoftwareCipher()
    private val builtOn = mutableListOf<String>()
    private val signIns by lazy {
        ChatGptSignIns(
            ChatGptVaultFiles(File(temp.root, "chatgpt"), cipher),
            lazyOf(temp.root),
            io,
            { vault, hostIds, io, scope ->
                builtOn += Thread.currentThread().name.substringBefore(" @")
                issuer.builder.build(vault, hostIds, io, scope)
            },
        )
    }
    private val keys by lazy { CredentialStore(File(temp.root, "credentials"), cipher, io) }
    private val credentials by lazy { AppCredentials(keys, signIns) }

    @After
    fun close() {
        issuer.close()
        pool.shutdown()
    }

    private fun <T> run(block: suspend () -> T): T = runBlocking { withTimeout(60.seconds) { block() } }

    private suspend fun signIn(ref: SecretRef = REF) {
        val page = signIns.chatGpt().newRegistration(ref)
        val outcome = page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent"))
        assertEquals(SignInResult.SIGNED_IN, outcome.result)
    }

    /** The plan's token, or what was thrown instead, for the assertion on it to fail. */
    private suspend fun token(rejected: String? = null): String? =
        try {
            credentials.secret(Credential.ChatGptPlan(REF), rejected?.let(::SecretValue))?.value
        } catch (refused: ModelError) {
            "refused: ${refused.javaClass.simpleName}"
        }

    @Test
    fun eachKindComesFromItsOwnStoreEvenUnderTheSameRef() =
        run {
            keys.put(REF, KEY)
            signIn()

            assertEquals(KEY, credentials.secret(Credential.ApiKey(REF), null)?.value)
            assertEquals("test-access-1", token())
            assertNull(credentials.secret(Credential.None, null))
        }

    @Test
    fun aKindWithNothingUnderTheRefFailsThoughTheOtherStoreHasTheRef() {
        run { signIn() }
        assertThrows(ModelError.Auth::class.java) { run { credentials.secret(Credential.ApiKey(REF), null) } }

        val other = SecretRef("another-ref")
        keys.put(other, KEY)
        assertThrows(ModelError::class.java) { run { credentials.secret(Credential.ChatGptPlan(other), null) } }
    }

    /** Such a ref can only come from settings edited by hand. */
    @Test
    fun aRefNoRecordCanHaveIsASignInThatIsMissing() {
        for (bad in listOf(SecretRef("r".repeat(101)), SecretRef("chatgpt-" + '\uD800'))) {
            val access = runCatching { run { signIns.access(bad) } }
            val refused = runCatching { run { credentials.secret(Credential.ChatGptPlan(bad), null) } }
            assertEquals(Result.success(PlanAccess.SIGN_IN_NEEDED), access)
            assertEquals(ModelError.Auth::class.java, refused.exceptionOrNull()?.javaClass)
        }
    }

    @Test
    fun aRejectedTokenIsRenewed() =
        run {
            signIn()
            assertEquals("test-access-1", token())
            assertEquals("test-access-2", token(rejected = "test-access-1"))
            assertEquals("a token already replaced renews nothing", "test-access-2", token(rejected = "test-access-1"))
        }

    @Test
    fun aRefusedTokenIsRenewedBeforeTheNextRequestAndAKeysRefusalTouchesNoSignIn() =
        run {
            signIn()
            assertEquals("test-access-1", token())

            credentials.refused(Credential.ApiKey(REF), SecretValue("test-access-1"))
            credentials.refused(Credential.None, SecretValue("test-access-1"))
            assertEquals("test-access-1", token())

            credentials.refused(Credential.ChatGptPlan(REF), SecretValue("test-access-1"))
            assertEquals("test-access-2", token())
        }

    @Test
    fun theSignInCodeIsBuiltOnceOnTheIoThreadAndOnlyForASignIn() =
        run {
            keys.put(REF, KEY)
            credentials.secret(Credential.ApiKey(REF), null)
            credentials.secret(Credential.None, null)
            credentials.refused(Credential.ApiKey(REF), SecretValue(KEY))
            assertEquals(emptyList<String>(), builtOn)

            signIn()
            token()
            AppCredentials(keys, signIns).secret(Credential.ChatGptPlan(REF), null)
            assertEquals(listOf(IO_THREAD), builtOn)
        }

    /** Sign-in code that takes a while to build, each time counted in [builds]. */
    private fun slowlyBuilt(builds: AtomicInteger) =
        ChatGptSignIns(
            ChatGptVaultFiles(File(temp.root, "chatgpt"), cipher),
            lazyOf(temp.root),
            io,
            { vault, hostIds, io, scope ->
                builds.incrementAndGet()
                Thread.sleep(BUILDING_MS)
                issuer.builder.build(vault, hostIds, io, scope)
            },
        )

    /** Two of them would each renew a sign-in with the same refresh token, which can end it. */
    @Test
    fun manyFirstUsesAtOnceBuildTheSignInCodeOnce() =
        run {
            val builds = AtomicInteger()
            val slow = slowlyBuilt(builds)
            val got = coroutineScope { List(IO_THREADS) { async { slow.chatGpt() } }.awaitAll() }
            assertEquals(listOf(1, 1), listOf(builds.get(), got.distinct().size))
        }

    @Test
    fun signInsAreKeptInTheAppsFilesAndSurviveARestart() =
        run {
            signIn()
            val files = ChatGptVaultFiles(File(temp.root, "chatgpt"), cipher)
            assertEquals(setOf(REF), files.refs())
            assertTrue(File(temp.root, "chatgpt-host-id").readText().startsWith("urn:uuid:"))

            val restarted = ChatGptSignIns(files, lazyOf(temp.root), io, issuer.builder)
            assertEquals(SessionState.SIGNED_IN, restarted.sessions().status(REF).state)
            assertEquals("test-access-1", restarted.sessions().secret(REF, null).value)
        }

    private companion object {
        val REF = SecretRef("one-ref")
        const val KEY = "synthetic-key"
        const val IO_THREAD = "sign-in-io"
        const val IO_THREADS = 4

        /** Long enough for every thread to ask while the first still builds. */
        const val BUILDING_MS = 200L
    }
}
