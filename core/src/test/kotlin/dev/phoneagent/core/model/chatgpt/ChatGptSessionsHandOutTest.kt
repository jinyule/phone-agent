@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** When [ChatGptSessions] hands a token out: only while it is usable, in coroutine time on both clocks. */
class ChatGptSessionsHandOutTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val disk = FakeVault()
    private val tokens = FakeTokens()

    /** How long each write of a signed-in record takes. */
    private var signedInWrite = 0.seconds

    private val vault =
        object : ChatGptVault by disk {
            override suspend fun write(
                ref: SecretRef,
                record: ByteArray,
            ) {
                if (decodedRecord(record) is SessionRecord.SignedIn) delay(signedInWrite)
                disk.write(ref, record)
            }
        }

    private fun TestScope.sessions() =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
            revocation = { REVOKE_URL },
            clock = { NOW_MS + testScheduler.currentTime },
            time = testScheduler.timeSource,
            scope = backgroundScope,
        )

    @Test
    fun `a token that expired while it was being saved is not handed out, and is renewed next time`() =
        runTest {
            disk.put(ref, signedIn(1))
            signedInWrite = 61.seconds
            tokens.refreshReplies += { granted(2, lifetimeS = 60) }
            tokens.refreshReplies += { granted(3) }
            val sessions = sessions()
            val waiting = List(2) { async { failure { sessions.secret(ref, SecretValue("test-access-1")) } } }
            val errors = waiting.map { it.await() }
            errors.forEach { assertInstanceOf(ModelError.Network::class.java, it) }
            assertEquals(List(2) { LATE }, errors.map { it.message }, "callers of one renewal share its outcome")
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
            assertEquals(61_000L, testScheduler.currentTime)
            val kept = assertInstanceOf(SessionRecord.SignedIn::class.java, disk.record(ref))
            assertEquals("test-refresh-2", kept.tokens.refreshToken, "the new refresh token is kept")

            signedInWrite = 0.seconds
            assertEquals("test-access-3", sessions.secret(ref, null).value)
            assertEquals(listOf("test-refresh-1", "test-refresh-2"), tokens.refreshed)
        }

    @Test
    fun `a token saved just before it expires is handed out, one saved as it expires is not`() =
        runTest {
            disk.put(ref, signedIn(1))
            signedInWrite = 59_999.milliseconds
            tokens.refreshReplies += { granted(2, lifetimeS = 60) }
            val sessions = sessions()
            assertEquals("test-access-2", sessions.secret(ref, SecretValue("test-access-1")).value)
            signedInWrite = 60.seconds
            tokens.refreshReplies += { granted(3, lifetimeS = 60) }
            val error = failure { sessions.secret(ref, SecretValue("test-access-2")) }
            assertEquals(LATE, error.message)
            assertEquals(listOf("test-refresh-1", "test-refresh-2"), tokens.refreshed)
        }

    @Test
    fun `a token is not handed out while the clock is before its issue`() =
        runTest {
            disk.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2) }
            var now = NOW_MS
            val sessions =
                ChatGptSessions(
                    vault =
                        object : ChatGptVault by disk {
                            override suspend fun write(
                                ref: SecretRef,
                                record: ByteArray,
                            ) {
                                // The clock is set back while the renewed record is written.
                                if (decodedRecord(record) is SessionRecord.SignedIn) now -= 1
                                disk.write(ref, record)
                            }
                        },
                    tokens = tokens,
                    idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
                    revocation = { REVOKE_URL },
                    clock = { now },
                    time = testScheduler.timeSource,
                    scope = backgroundScope,
                )
            val error = failure { sessions.secret(ref, SecretValue("test-access-1")) }
            assertEquals(LATE, error.message)
        }

    private companion object {
        const val LATE = "network: ChatGPT sign-in was renewed too late to use; try again"
    }
}
