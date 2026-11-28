@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * [ChatGptSessions.refused]: the token a plan request last sent before it ended with a 401 is
 * renewed before it goes out again, in memory only.
 */
class ChatGptSessionsRefusedTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val vault = FakeVault()
    private val tokens = FakeTokens()

    private fun TestScope.sessions(): ChatGptSessions =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens = { _, _, _, _ -> IdTokenCheck.Valid(IdClaims("user-test-1", null, null, null, false)) },
            revocation = { REVOKE_URL },
            clock = { NOW_MS },
            time = testScheduler.timeSource,
            scope = backgroundScope,
        )

    private suspend fun ChatGptSessions.token(): String = secret(ref, null).value

    /** The token handed out, or the class and message of what was thrown, for the assertion on it to fail. */
    private suspend fun ChatGptSessions.handOut(rejected: String? = null): String =
        try {
            secret(ref, rejected?.let { SecretValue(it) }).value
        } catch (expected: ModelError) {
            "${expected::class.simpleName}: ${expected.message}"
        }

    @Test
    fun `the refused token is renewed before anything goes out, once, with nothing written and nothing ended`() =
        runTest {
            vault.put(ref, signedIn(1))
            val sessions = sessions()
            assertEquals("test-access-1", sessions.token())
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals(emptyList<SessionRecord>(), vault.written, "a refusal is not written")
            assertEquals(SessionState.SIGNED_IN, sessions.status(ref).state, "a refusal ends nothing")
            assertEquals(emptyList<String>(), tokens.refreshed)
            tokens.refreshReplies += { granted(2) }
            assertEquals("test-access-2", sessions.token())
            assertEquals("test-access-2", sessions.token())
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a refused token that is no longer the current one changes nothing`() =
        runTest {
            vault.put(ref, signedIn(2))
            tokens.refreshReplies += { granted(3) }
            val sessions = sessions()
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals("test-access-2", sessions.token())
            assertEquals(emptyList<String>(), tokens.refreshed)
        }

    @Test
    fun `a refusal renews once, even when the renewal gives the same access token back`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { TokenReply.Granted(Grant("test-access-1", "test-refresh-2", null, 3600, null)) }
            tokens.refreshReplies += { granted(3) }
            val sessions = sessions()
            assertEquals("test-access-1", sessions.token())
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals("test-access-1", sessions.token())
            assertEquals("test-access-1", sessions.token())
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a late refusal for an old token cannot hide a refusal for the current token`() =
        runTest {
            vault.put(ref, signedIn(2))
            tokens.refreshReplies += { granted(3) }
            val sessions = sessions()
            assertEquals("test-access-2", sessions.token())
            sessions.refused(ref, SecretValue("test-access-2"))
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals("test-access-3", sessions.token())
            assertEquals(listOf("test-refresh-2"), tokens.refreshed)
        }

    @Test
    fun `a refusal counts only for the token this process holds as current`() =
        runTest {
            vault.put(ref, signedIn(1))
            val sessions = sessions()
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals("test-access-1", sessions.token(), "not read yet: no current token to refuse")
            sessions.refused(ref, SecretValue("test-access-9"))
            assertEquals("test-access-1", sessions.token(), "never handed out")
            assertEquals(emptyList<String>(), tokens.refreshed)
            assertEquals(1, vault.reads, "a refusal reads nothing")
        }

    @Test
    fun `a refusal of the token a running renewal replaces adds no second renewal`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { withTimeout(5.seconds) { gate.await() } }
            tokens.refreshReplies += { granted(3) }
            val sessions = sessions()
            val renewing = async { sessions.secret(ref, SecretValue("test-access-1")).value }
            runCurrent()
            sessions.refused(ref, SecretValue("test-access-1"))
            gate.complete(granted(2))
            assertEquals("test-access-2", withTimeout(5.seconds) { renewing.await() })
            assertEquals("test-access-2", sessions.token())
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a refusal holds through a renewal that kept the tokens, and the token is renewed after the pause`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.refreshReplies += { TokenReply.Refused("slow_down", 429, null) }
            tokens.refreshReplies += { granted(2) }
            val sessions = sessions()
            assertEquals("test-access-1", sessions.token())
            sessions.refused(ref, SecretValue("test-access-1"))
            assertInstanceOf(ModelError.RateLimited::class.java, failure { sessions.token() })
            assertInstanceOf(
                ModelError.RateLimited::class.java,
                failure { sessions.token() },
                "not handed out during the pause",
            )
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
            delay(30.seconds)
            assertEquals("test-access-2", sessions.handOut())
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a renewal whose marker could not be written leaves the last token known, so its refusal counts`() =
        runTest(timeout = 10.seconds) {
            vault.put(ref, signedIn(1))
            val sessions = sessions()
            assertEquals("test-access-1", sessions.handOut())
            vault.failWrites = 1
            assertEquals(STORAGE, sessions.handOut(rejected = "test-access-1"))
            val reads = vault.reads
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals(reads, vault.reads, "a refusal reads nothing")
            assertEquals(emptyList<String>(), tokens.refreshed, "nothing was sent")
            tokens.refreshReplies += { granted(2) }
            assertEquals("test-access-2", sessions.handOut(), "the refused token does not go out")
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a refusal taken before a marker write that failed still counts`() =
        runTest(timeout = 10.seconds) {
            vault.put(ref, signedIn(1))
            val sessions = sessions()
            assertEquals("test-access-1", sessions.handOut())
            sessions.refused(ref, SecretValue("test-access-1"))
            vault.failWrites = 1
            assertEquals(STORAGE, sessions.handOut())
            tokens.refreshReplies += { granted(2) }
            assertEquals("test-access-2", sessions.handOut(), "the refused token does not go out")
        }

    @Test
    fun `a refusal for a ref with no record changes nothing`() =
        runTest {
            val sessions = sessions()
            sessions.refused(ref, SecretValue("test-access-1"))
            assertEquals(0, vault.reads, "a refusal reads nothing")
            assertEquals(SessionState.MISSING, sessions.status(ref).state)
        }

    private companion object {
        const val STORAGE = "Auth: authentication failed: ChatGPT sign-in could not be saved; try again"
    }
}
