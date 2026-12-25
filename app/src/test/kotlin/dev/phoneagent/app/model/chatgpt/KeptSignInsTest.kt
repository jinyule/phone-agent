package dev.phoneagent.app.model.chatgpt

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.phoneagent.app.model.credential.ChatGptVaultFiles
import dev.phoneagent.app.model.credential.SoftwareCipher
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.chatgpt.CallbackPage
import dev.phoneagent.core.model.chatgpt.ChatGptEndpoints
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/** The sign-ins the settings list: every record kept, with what the user can tell it by. */
@RunWith(AndroidJUnit4::class)
class KeptSignInsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val issuer = LocalIssuer()
    private val dir by lazy { File(folder.root, "vault") }
    private val signIns by lazy { signInsOn() }

    private fun signInsOn(io: CoroutineDispatcher = Dispatchers.IO) =
        ChatGptSignIns(ChatGptVaultFiles(dir, SoftwareCipher()), lazyOf(folder.newFolder()), io, issuer.builder)

    @After
    fun close() = issuer.close()

    private suspend fun signIn(ref: SecretRef) {
        val page = signIns.chatGpt().newRegistration(ref)
        check(page.signIn(issuer.browser, CallbackPage("Sign-in", "Go back")).result.signedIn)
    }

    @Test
    fun everySignInIsListedOldestFirstUntilItIsDeleted() =
        runBlocking {
            assertEquals(emptyList<KeptSignIn>(), signIns.kept())
            // Their names sort the other way round.
            signIn(SECOND)
            delay(2.milliseconds)
            issuer.scopes = ChatGptEndpoints.SCOPES.removeSuffix(" " + ChatGptEndpoints.PLAN_SCOPE)
            signIn(FIRST)

            fun shown(kept: List<KeptSignIn>?) = kept.orEmpty().map { Triple(it.ref, it.email, it.access) }
            assertEquals(
                listOf(
                    Triple(SECOND, "someone@example.test", PlanAccess.READY),
                    Triple(FIRST, "someone@example.test", PlanAccess.PLAN_OFF),
                ),
                shown(signIns.kept()),
            )
            assertTrue(signIns.kept().orEmpty().all { checkNotNull(it.sinceMs) > 0 })

            signIns.signOut(SECOND)
            assertEquals(listOf(PlanAccess.SIGN_IN_NEEDED, PlanAccess.PLAN_OFF), signIns.kept()?.map { it.access })
            signIns.delete(SECOND)
            assertEquals(listOf(FIRST), signIns.kept()?.map { it.ref })
        }

    @Test
    fun aRecordNobodyCanReadIsListedLastAndCanBeDeleted() =
        runBlocking {
            signIn(SECOND)
            val unreadable = checkNotNull(dir.listFiles()).single().readBytes()
            signIns.signOut(SECOND)
            val hex = FIRST.value.toByteArray().joinToString("") { "%02x".format(Locale.ROOT, it) }
            File(dir, "$hex.bin").writeBytes(unreadable)

            val kept = signIns.kept().orEmpty()
            assertEquals(listOf(SECOND, FIRST), kept.map { it.ref })
            assertEquals(
                listOf(null, null, PlanAccess.SIGN_IN_NEEDED),
                kept.last().run { listOf(email, sinceMs, access) },
            )
            assertTrue(signIns.delete(FIRST).deleted)
            assertEquals(listOf(SECOND), signIns.kept()?.map { it.ref })
        }

    @Test
    fun recordsThatCannotBeListedAreNotTakenForNone() =
        runBlocking {
            check(dir.createNewFile())
            assertEquals(null, signIns.kept())
        }

    @Test
    fun itsTextLeavesTheAddressOut() {
        val text = KeptSignIn(FIRST, "someone@example.test", PlanAccess.READY, 1).toString()
        assertFalse(text, "someone" in text)
    }

    private companion object {
        val FIRST = SecretRef("chatgpt/a")
        val SECOND = SecretRef("chatgpt/b")
    }
}
