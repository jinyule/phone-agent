package dev.phoneagent.app.signin

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.ModelServices
import dev.phoneagent.app.model.chatgpt.LocalIssuer
import dev.phoneagent.app.model.chatgpt.PlanAccess
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.CallbackPage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** A device test leaves the user's own ChatGPT sign-ins as they are. */
@RunWith(AndroidJUnit4::class)
class OwnSignInsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val services by lazy {
        ModelServices(
            lazyOf(folder.newFolder()),
            lazyOf(folder.newFolder()),
            SoftwareCipher(),
            chatGpt = issuer.builder,
        )
    }
    private val own by lazy { OwnSignIns(services) }

    @After
    fun close() = issuer.close()

    private suspend fun signIn(ref: SecretRef) {
        val page = services.chatGptSignIns.chatGpt().newRegistration(ref)
        check(page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back to PhoneAgent")).result.signedIn)
    }

    private suspend fun left() = own.kept().map { it.ref to it.access }

    private fun revocations() = issuer.requests.count { it.startsWith("/oauth/revoke") }

    @Test
    fun withASignInOfTheUsersItFailsAndDeletesOnlyWhatCameAfter() {
        runBlocking { signIn(USERS) }
        assertThrows(AssertionError::class.java) { runBlocking { own.requireNone() } }
        runBlocking {
            own.deleteOwn()
            assertEquals(listOf(USERS to PlanAccess.READY) to 0, left() to revocations())

            signIn(OWN)
            own.deleteOwn()
            assertEquals(listOf(USERS to PlanAccess.READY) to 1, left() to revocations())
        }
    }

    @Test
    fun beforeItLookedItDeletesNothing() =
        runBlocking {
            signIn(USERS)
            own.deleteOwn()
            assertEquals(listOf(USERS to PlanAccess.READY) to 0, left() to revocations())
        }

    @Test
    fun withNoneItRunsAndDeletesItsOwn() =
        runBlocking {
            own.requireNone()
            signIn(OWN)
            own.deleteOwn()
            assertEquals(emptyList<Any>() to 1, left() to revocations())
        }

    private companion object {
        val USERS = SecretRef("chatgpt/users")
        val OWN = SecretRef("chatgpt/own")
    }
}
