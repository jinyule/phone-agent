@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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

    private fun TestScope.sessions(clock: WallClock = WallClock { NOW_MS + testScheduler.currentTime }) =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
            revocation = { REVOKE_URL },
            clock = clock,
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

    @Test
    fun `a waiter that resumes once the renewed token has expired gets nothing, and the next caller renews`() =
        runTest(timeout = 10.seconds) {
            var now = NOW_MS
            disk.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2, lifetimeS = 60) }
            tokens.refreshReplies += { granted(3) }
            val sessions = sessions { now }
            assertEquals(LATE, lateWaiter(sessions, "test-access-1") { now += 60_000 })
            val kept = assertInstanceOf(SessionRecord.SignedIn::class.java, disk.record(ref))
            assertEquals("test-refresh-2", kept.tokens.refreshToken, "the new refresh token is kept")
            assertEquals("test-access-3", sessions.secret(ref, null).value)
            assertEquals(listOf("test-refresh-1", "test-refresh-2"), tokens.refreshed)
        }

    @Test
    fun `a waiter that resumes late while the renewed token is still usable gets it`() =
        runTest(timeout = 10.seconds) {
            var now = NOW_MS
            disk.put(ref, signedIn(1))
            tokens.refreshReplies += { granted(2, lifetimeS = 60) }
            val sessions = sessions { now }
            assertEquals("test-access-2", lateWaiter(sessions, "test-access-1") { now += 59_999 })
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a waiter that resumes once a kept token has expired gets the renewal's failure`() =
        runTest(timeout = 10.seconds) {
            var now = NOW_MS
            // Issued 58 minutes ago for an hour: due, and usable for 2 more minutes.
            disk.put(ref, signedIn(1, issuedAtMs = NOW_MS - 58 * 60_000L))
            tokens.refreshReplies += { TokenReply.NotSent }
            tokens.refreshReplies += { TokenReply.NotSent }
            assertEquals("test-access-1", lateWaiter(sessions { now }) { now += 119_999 })
            now = NOW_MS
            assertEquals(NOT_SENT, lateWaiter(sessions { now }) { now += 120_000 }, "expired before it resumed")
            assertEquals(listOf("test-refresh-1", "test-refresh-1"), tokens.refreshed)
        }

    /**
     * What a caller that had [rejected] gets when its dispatcher runs again only after the renewal
     * it waits on, if any, settled and [meanwhile] ran: the token, or the message of what it threw.
     */
    private suspend fun TestScope.lateWaiter(
        sessions: ChatGptSessions,
        rejected: String? = null,
        meanwhile: () -> Unit,
    ): String {
        val callerScheduler = TestCoroutineScheduler()
        val callerJob = SupervisorJob()
        val waiter =
            CoroutineScope(callerJob + StandardTestDispatcher(callerScheduler)).async {
                try {
                    sessions.secret(ref, rejected?.let { SecretValue(it) }).value
                } catch (expected: ModelError) {
                    expected.message.orEmpty()
                }
            }
        try {
            callerScheduler.runCurrent()
            runCurrent()
            meanwhile()
            callerScheduler.runCurrent()
            return withTimeout(5.seconds) { waiter.await() }
        } finally {
            callerJob.cancel()
            callerScheduler.runCurrent()
            withTimeout(5.seconds) { callerJob.join() }
        }
    }

    private companion object {
        const val LATE = "network: ChatGPT sign-in was renewed too late to use; try again"
        const val NOT_SENT = "network: ChatGPT sign-in could not be renewed: the request did not go out"
    }
}
