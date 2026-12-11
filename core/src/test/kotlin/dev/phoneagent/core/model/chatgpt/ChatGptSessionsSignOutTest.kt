@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * Sign-out, deletion, status and sign-in commits of [ChatGptSessions].
 */
class ChatGptSessionsSignOutTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val vault = FakeVault()
    private val tokens = FakeTokens()
    private var revocationUrl: suspend () -> HttpUrl? = { REVOKE_URL }

    private fun TestScope.sessions(scope: CoroutineScope = backgroundScope): ChatGptSessions =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens = { _, _, _, _ -> IdTokenCheck.Invalid(IdTokenProblem.FORM) },
            revocation = { revocationUrl() },
            clock = { NOW_MS },
            time = testScheduler.timeSource,
            scope = scope,
        )

    @Test
    fun `sign-out stops handing out, saves the sign-out with the refresh token, revokes it, then saves the result`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.revokeReplies +=
                {
                    val signingOut = assertInstanceOf(SessionRecord.SigningOut::class.java, vault.record(ref))
                    assertEquals("test-refresh-1", signingOut.revocable)
                    Revoked.CONFIRMED
                }
            val sessions = sessions()
            assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
            assertEquals(listOf("test-refresh-1"), tokens.revoked)
            assertEquals(listOf(TEST_CLIENT), tokens.clientIds)
            val out = assertInstanceOf(SessionRecord.SignedOut::class.java, vault.record(ref))
            assertTrue(out.revoked)
            assertEquals(
                TEST_CLIENT to "user-test-1",
                out.registration.clientId to out.registration.subject,
                "the registration stays",
            )
            assertInstanceOf(ModelError.SignInExpired::class.java, failure { sessions.secret(ref, null) })
            assertEquals(SessionState.SIGNED_OUT, sessions.status(ref).state)
            assertEquals(
                SignOutResult.CONFIRMED,
                sessions.signOut(ref),
                "again: the result stands, nothing is revoked twice",
            )
            assertEquals(1, tokens.revoked.size)
        }

    @Test
    fun `a sign-out during a renewal waits for it and revokes the new refresh token`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { gate.await() }
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val sessions = sessions()
            val waiter = async { failure { sessions.secret(ref, SecretValue("test-access-1")) } }
            runCurrent()
            val signOut = async { sessions.signOut(ref) }
            runCurrent()
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                failure { sessions.secret(ref, null) },
                "stopped at once",
            )
            assertEquals(SessionState.SIGNING_OUT, sessions.status(ref).state)
            assertEquals(emptyList<String>(), tokens.revoked, "not before the renewal ends")
            gate.complete(granted(2))
            assertEquals(SignOutResult.CONFIRMED, signOut.await())
            assertInstanceOf(
                ModelError.SignInExpired::class.java,
                waiter.await(),
                "the renewal's waiter gets no token either",
            )
            assertEquals(listOf("test-refresh-2"), tokens.revoked)
            assertInstanceOf(SessionRecord.SignedOut::class.java, vault.record(ref))
            assertEquals(
                listOf("Refreshing", "SignedIn", "SigningOut", "SignedOut"),
                vault.written.map { it.javaClass.simpleName },
            )
        }

    @Test
    fun `with no refresh token certainly the latest, sign-out ends here, unconfirmed`() =
        runTest {
            val records =
                listOf(
                    SessionRecord.Refreshing(TEST_REGISTRATION, testTokens(1)),
                    SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.UNCERTAIN),
                    SessionRecord.SigningOut(TEST_REGISTRATION, revocable = null),
                )
            val results =
                records.map { record ->
                    vault.put(ref, record)
                    sessions().signOut(ref) to vault.record(ref)?.javaClass?.simpleName
                }
            assertEquals(List(3) { SignOutResult.UNCONFIRMED to "SignedOut" }, results)
            assertEquals(emptyList<String>(), tokens.revoked)
        }

    @Test
    fun `a sign-out begun by another run is finished with its refresh token`() =
        runTest {
            vault.put(ref, SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-1"))
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val sessions = sessions()
            assertEquals(SessionState.SIGNING_OUT, sessions.status(ref).state)
            assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
            assertEquals(listOf("test-refresh-1"), tokens.revoked)
        }

    @Test
    fun `a sign-out record whose token to revoke is out of shape is lost, and nothing is revoked`() =
        runTest {
            vault.put(ref, SessionRecord.SigningOut(TEST_REGISTRATION, "test not a token"))
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val sessions = sessions()
            assertEquals(SessionState.LOST, sessions.status(ref).state)
            assertEquals(SignOutResult.NOT_SIGNED_OUT, sessions.signOut(ref))
            assertEquals(emptyList<String>(), tokens.revoked)
            val deletion = sessions.delete(ref)
            assertEquals(SignOutResult.UNCONFIRMED to true, deletion.signOut to deletion.deleted, "deleted at once")
            assertEquals(false, vault.has(ref))
        }

    @Test
    fun `revocation tries three times, 1 s then 2 s apart, and stops at a refusal or a confirmation`() =
        runTest {
            val times = mutableListOf<Long>()

            fun answer(revoked: Revoked): suspend () -> Revoked =
                {
                    times += testScheduler.currentTime
                    revoked
                }
            vault.put(ref, signedIn(1))
            repeat(3) { tokens.revokeReplies += answer(Revoked.FAILED) }
            assertEquals(SignOutResult.UNCONFIRMED, sessions().signOut(ref))
            assertEquals(listOf(0L, 1000L, 3000L), times.map { it - times[0] })
            assertFalse((vault.record(ref) as SessionRecord.SignedOut).revoked)

            val refused = SecretRef("chatgpt-test-2")
            vault.put(refused, signedIn(1))
            tokens.revokeReplies += answer(Revoked.REFUSED)
            assertEquals(SignOutResult.UNCONFIRMED, sessions().signOut(refused))

            val later = SecretRef("chatgpt-test-3")
            vault.put(later, signedIn(1))
            tokens.revokeReplies += answer(Revoked.FAILED)
            tokens.revokeReplies += answer(Revoked.CONFIRMED)
            assertEquals(SignOutResult.CONFIRMED, sessions().signOut(later))
            assertEquals(6, tokens.revoked.size)
        }

    @Test
    fun `revocation takes at most 10 s a POST and 30 s in all, the last POST getting what is left`() =
        runTest {
            vault.put(ref, signedIn(1))
            val cut = mutableListOf<Long>()
            repeat(3) {
                tokens.revokeReplies +=
                    {
                        val started = testScheduler.currentTime
                        try {
                            awaitCancellation()
                        } finally {
                            cut += testScheduler.currentTime - started
                        }
                    }
            }
            val started = testScheduler.currentTime
            assertEquals(SignOutResult.UNCONFIRMED, sessions().signOut(ref))
            assertEquals(30_000L, testScheduler.currentTime - started)
            assertEquals(listOf(10_000L, 10_000L, 7_000L), cut)
        }

    @Test
    fun `a slow discovery counts against the 30 s, and no endpoint means no POST`() =
        runTest {
            vault.put(ref, signedIn(1))
            revocationUrl =
                {
                    delay(25.seconds)
                    REVOKE_URL
                }
            val cut = mutableListOf<Long>()
            tokens.revokeReplies +=
                {
                    val started = testScheduler.currentTime
                    try {
                        awaitCancellation()
                    } finally {
                        cut += testScheduler.currentTime - started
                    }
                }
            assertEquals(SignOutResult.UNCONFIRMED, sessions().signOut(ref))
            assertEquals(listOf(5_000L), cut)

            val none = SecretRef("chatgpt-test-2")
            vault.put(none, signedIn(1))
            revocationUrl = { null }
            assertEquals(SignOutResult.UNCONFIRMED, sessions().signOut(none))
            assertEquals(1, tokens.revoked.size)
        }

    @Test
    fun `a sign-out that cannot be saved changes nothing and tokens go out again`() =
        runTest {
            vault.put(ref, signedIn(1))
            vault.failWrites = 1
            val sessions = sessions()
            assertEquals(SignOutResult.NOT_SIGNED_OUT, sessions.signOut(ref))
            assertEquals(emptyList<String>(), tokens.revoked)
            assertEquals("test-access-1", sessions.secret(ref, null).value)
            assertEquals(SessionState.SIGNED_IN, sessions.status(ref).state)
        }

    @Test
    fun `a sign-out whose result cannot be saved stays stopped, and signing out again finishes it`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.revokeReplies +=
                {
                    vault.failWrites = 1
                    Revoked.CONFIRMED
                }
            val sessions = sessions()
            assertEquals(SignOutResult.INCOMPLETE, sessions.signOut(ref))
            assertInstanceOf(SessionRecord.SigningOut::class.java, vault.record(ref))
            assertInstanceOf(ModelError.SignInExpired::class.java, failure { sessions.secret(ref, null) })
            assertEquals(SessionState.SIGNING_OUT, sessions.status(ref).state)
            tokens.revokeReplies += { Revoked.CONFIRMED }
            assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
            assertInstanceOf(SessionRecord.SignedOut::class.java, vault.record(ref))
        }

    @Test
    fun `a caller that stops waiting does not stop the sign-out`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<Revoked>()
            tokens.revokeReplies += { gate.await() }
            val sessions = sessions()
            val caller = async { sessions.signOut(ref) }
            runCurrent()
            caller.cancel()
            gate.complete(Revoked.CONFIRMED)
            runCurrent()
            assertTrue((vault.record(ref) as SessionRecord.SignedOut).revoked)
        }

    @Test
    fun `a sign-out that throws fails its caller only, and signing out again finishes it`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.revokeReplies += { throw BrokenEndpoint() }
            val shared = Job()
            val sessions = sessions(CoroutineScope(backgroundScope.coroutineContext + shared))
            assertInstanceOf(BrokenEndpoint::class.java, broken { sessions.signOut(ref) })
            assertTrue(shared.isActive, "the scope the sessions were given goes on")
            assertEquals(SessionState.SIGNING_OUT, sessions.status(ref).state)
            tokens.revokeReplies += { Revoked.CONFIRMED }
            assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
            shared.cancel()
        }

    @Test
    fun `nothing to sign out of is not a sign-out`() =
        runTest {
            val sessions = sessions()
            assertEquals(SignOutResult.NOT_SIGNED_OUT, sessions.signOut(ref))
            vault.put(ref, signedIn(1))
            vault.readFailure = VaultUnavailable("test: busy")
            assertEquals(SignOutResult.NOT_SIGNED_OUT, sessions.signOut(ref))
            vault.readFailure = null
            assertEquals("test-access-1", sessions.secret(ref, null).value, "handing out goes on")
            vault.put(SecretRef("chatgpt-test-2"), SessionRecord.SignedOut(TEST_REGISTRATION, revoked = false))
            assertEquals(SignOutResult.UNCONFIRMED, sessions.signOut(SecretRef("chatgpt-test-2")))
        }

    @Test
    fun `delete signs out, then deletes the record`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val sessions = sessions()
            val deletion = sessions.delete(ref)
            assertEquals(SignOutResult.CONFIRMED to true, deletion.signOut to deletion.deleted)
            assertFalse(vault.has(ref))
            assertEquals(SessionState.MISSING, sessions.status(ref).state)
            assertEquals("ChatGPT sign-in not found; sign in again", failure { sessions.secret(ref, null) }.detail())
            assertEquals("Deletion(CONFIRMED, deleted=true)", deletion.toString())
        }

    @Test
    fun `a record missing or lost is deleted at once, an unreadable one is not deleted`() =
        runTest {
            val sessions = sessions()
            vault.putBytes(ref, "not a record".toByteArray())
            val lost = sessions.delete(ref)
            assertEquals(SignOutResult.UNCONFIRMED to true, lost.signOut to lost.deleted)
            assertFalse(vault.has(ref))
            val missing = sessions.delete(ref)
            assertEquals(SignOutResult.UNCONFIRMED to true, missing.signOut to missing.deleted)
            vault.put(ref, signedIn(1))
            vault.readFailure = VaultUnavailable("test: busy")
            val unreadable = sessions.delete(SecretRef("chatgpt-test-2"))
            assertEquals(SignOutResult.NOT_SIGNED_OUT to false, unreadable.signOut to unreadable.deleted)
            assertEquals(emptyList<String>(), tokens.revoked)
        }

    @Test
    fun `a delete that fails leaves the record signed out, and one whose sign-out is incomplete deletes nothing`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.revokeReplies += { Revoked.CONFIRMED }
            vault.deleteFailure = IOException("test: delete refused")
            val sessions = sessions()
            assertEquals(false, sessions.delete(ref).deleted)
            assertInstanceOf(SessionRecord.SignedOut::class.java, vault.record(ref))
            val other = SecretRef("chatgpt-test-2")
            vault.put(other, signedIn(1))
            tokens.revokeReplies +=
                {
                    vault.failWrites = 1
                    Revoked.CONFIRMED
                }
            vault.deleteFailure = null
            val incomplete = sessions.delete(other)
            assertEquals(SignOutResult.INCOMPLETE to false, incomplete.signOut to incomplete.deleted)
            assertTrue(vault.has(other))
        }

    @Test
    fun `status shows each state, its reason, and the account's email and creation time`() =
        runTest {
            val records =
                mapOf(
                    "signed in" to signedIn(1),
                    "no plan" to signedIn(1, scopes = setOf("openid")),
                    "refreshing" to SessionRecord.Refreshing(TEST_REGISTRATION, testTokens(1)),
                    "expired" to SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.EXPIRED),
                    "signing out" to SessionRecord.SigningOut(TEST_REGISTRATION, null),
                    "signed out" to SessionRecord.SignedOut(TEST_REGISTRATION, revoked = true),
                )
            val seen =
                records.mapValues { (_, record) ->
                    vault.put(ref, record)
                    sessions().status(ref).let { "${it.state} ${it.signInReason}" }
                }
            assertEquals(
                mapOf(
                    "signed in" to "SIGNED_IN null",
                    "no plan" to "PLAN_DISABLED null",
                    "refreshing" to "NEEDS_SIGN_IN UNCERTAIN",
                    "expired" to "NEEDS_SIGN_IN EXPIRED",
                    "signing out" to "SIGNING_OUT null",
                    "signed out" to "SIGNED_OUT null",
                ),
                seen,
            )
            val status = sessions().status(ref)
            assertEquals("someone@example.test" to TEST_REGISTRATION.createdAtMs, status.email to status.createdAtMs)
            assertFalse(status.planNoticeShown)
            assertEquals("SessionStatus(SIGNED_OUT, null)", status.toString())
            vault.putBytes(ref, "{}".toByteArray())
            assertEquals(SessionState.LOST, sessions().status(ref).state)
            vault.readFailure = VaultUnavailable("test: busy")
            val unreadable = sessions().status(ref)
            assertEquals(SessionState.UNREADABLE, unreadable.state)
            assertNull(unreadable.email)
            assertNull(unreadable.createdAtMs)
        }

    @Test
    fun `a new registration commits into a free ref only`() =
        runTest {
            val sessions = sessions()
            assertEquals(Commit.DONE, sessions.commit(ref, signedIn(1), returning = false))
            assertEquals("test-access-1", sessions.secret(ref, null).value)
            assertEquals(Commit.NOT_NOW, sessions.commit(ref, signedIn(2), returning = false), "taken")
            vault.readFailure = VaultUnavailable("test: busy")
            assertEquals(
                Commit.NOT_NOW,
                sessions.commit(SecretRef("chatgpt-test-2"), signedIn(2), returning = false),
                "unreadable",
            )
            assertFalse(vault.has(SecretRef("chatgpt-test-2")))
            assertEquals("test-access-1", (vault.record(ref) as SessionRecord.SignedIn).tokens.accessToken)
        }

    @Test
    fun `the plan notice is saved once, and kept through sign-out and signing in again`() =
        runTest {
            vault.put(ref, signedIn(1))
            val sessions = sessions()
            assertFalse(sessions.status(ref).planNoticeShown)
            assertTrue(sessions.markPlanNoticeShown(ref))
            assertTrue(sessions.status(ref).planNoticeShown)
            val writes = vault.written.size
            assertTrue(sessions.markPlanNoticeShown(ref), "shown before")
            assertEquals(writes, vault.written.size, "nothing written again")
            tokens.revokeReplies += { Revoked.CONFIRMED }
            assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
            assertTrue(vault.record(ref)?.registration?.planNoticeShown == true, "kept through sign-out")
            assertEquals(Commit.DONE, sessions.commit(ref, signedIn(2), returning = true))
            val record = vault.record(ref) as SessionRecord.SignedIn
            assertEquals("test-access-2" to true, record.tokens.accessToken to record.registration.planNoticeShown)
        }

    @Test
    fun `the plan notice is saved in every state with the rest as it was, and not without a record or a write`() =
        runTest {
            val records =
                listOf(
                    signedIn(1),
                    SessionRecord.Refreshing(TEST_REGISTRATION, testTokens(1)),
                    SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.EXPIRED),
                    SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-1"),
                    SessionRecord.SignedOut(TEST_REGISTRATION, revoked = true),
                )
            val sessions = sessions()
            val wrong =
                records.withIndex().filter { (i, record) ->
                    val each = SecretRef("chatgpt-test-${i + 10}")
                    vault.put(each, record)
                    val expected = text(record).replace(NOTICE_UNSEEN, NOTICE_SEEN)
                    !sessions.markPlanNoticeShown(each) || vault.record(each)?.let(::text) != expected
                }
            assertEquals(emptyList<Any>(), wrong.map { it.index })
            assertFalse(sessions.markPlanNoticeShown(SecretRef("chatgpt-test-2")), "no record")
            vault.put(ref, signedIn(1))
            vault.failWrites = SessionLimits().saveAttempts
            assertFalse(sessions.markPlanNoticeShown(ref), "not written")
            assertFalse(sessions.status(ref).planNoticeShown)
        }

    @Test
    fun `the plan notice waits for a running renewal, which then keeps it`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { gate.await() }
            val sessions = sessions()
            val renewing = async { sessions.secret(ref, SecretValue("test-access-1")) }
            runCurrent()
            val marking = async { sessions.markPlanNoticeShown(ref) }
            runCurrent()
            assertFalse(marking.isCompleted)
            gate.complete(granted(2))
            assertEquals("test-access-2", renewing.await().value)
            assertTrue(marking.await())
            val record = vault.record(ref) as SessionRecord.SignedIn
            assertEquals("test-access-2" to true, record.tokens.accessToken to record.registration.planNoticeShown)
        }

    @Test
    fun `signing in again needs the same account, keeps the creation time, and ends a sign-out's stop`() =
        runTest {
            vault.put(ref, signedIn(1))
            tokens.revokeReplies += { Revoked.CONFIRMED }
            val sessions = sessions()
            assertEquals(SignOutResult.CONFIRMED, sessions.signOut(ref))
            val again = SessionRecord.SignedIn(TEST_REGISTRATION.copied(createdAtMs = NOW_MS), testTokens(2))
            assertEquals(Commit.DONE, sessions.commit(ref, again, returning = true))
            assertEquals("test-access-2", sessions.secret(ref, null).value)
            assertEquals(TEST_REGISTRATION.createdAtMs, vault.record(ref)?.registration?.createdAtMs)

            val accounts =
                mapOf(
                    "subject" to TEST_REGISTRATION.copied(subject = "user-test-2"),
                    "client" to TEST_REGISTRATION.copied(clientId = ClientId.parse("oaiapp_other")!!),
                    "issuer" to TEST_REGISTRATION.copied(issuer = "https://other.example.test"),
                )
            val results =
                accounts.mapValues { (_, registration) ->
                    sessions.commit(ref, SessionRecord.SignedIn(registration, testTokens(3)), true)
                }
            assertEquals(accounts.mapValues { Commit.OTHER_ACCOUNT }, results)
            assertEquals("test-access-2", sessions.secret(ref, null).value, "nothing replaced")
        }

    @Test
    fun `signing in again over a sign-out under way or a missing record changes nothing`() =
        runTest {
            vault.put(ref, SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-1"))
            val sessions = sessions()
            assertEquals(Commit.NOT_NOW, sessions.commit(ref, signedIn(2), returning = true))
            assertInstanceOf(SessionRecord.SigningOut::class.java, vault.record(ref))
            assertEquals(Commit.NOT_NOW, sessions.commit(SecretRef("chatgpt-test-2"), signedIn(2), returning = true))
            assertFalse(vault.has(SecretRef("chatgpt-test-2")))
        }

    @Test
    fun `a commit that cannot be saved drops the new tokens and keeps the record`() =
        runTest {
            vault.put(ref, signedIn(1))
            vault.failWrites = 3
            val sessions = sessions()
            assertEquals(Commit.SAVE_FAILED, sessions.commit(ref, signedIn(2), returning = true))
            assertEquals("test-access-1", sessions.secret(ref, null).value)
            vault.failWrites = 2
            assertEquals(Commit.DONE, sessions.commit(ref, signedIn(3), returning = true), "the third write took")
            assertEquals("test-access-3", sessions.secret(ref, null).value)
        }

    @Test
    fun `a commit waits for a running renewal, which then cannot overwrite it`() =
        runTest {
            vault.put(ref, signedIn(1))
            val gate = CompletableDeferred<TokenReply>()
            tokens.refreshReplies += { gate.await() }
            val sessions = sessions()
            val renewal = async { sessions.secret(ref, SecretValue("test-access-1")).value }
            runCurrent()
            val commit = async { sessions.commit(ref, signedIn(5), returning = true) }
            runCurrent()
            assertTrue(commit.isActive, "waiting")
            gate.complete(granted(2))
            assertEquals("test-access-2", renewal.await())
            assertEquals(Commit.DONE, commit.await())
            assertEquals("test-access-5", sessions.secret(ref, null).value)
        }

    @Test
    fun `limits are checked`() {
        val wrong =
            listOf(
                { SessionLimits(renewBefore = 0.seconds) },
                { SessionLimits(renewRetry = 0.seconds) },
                { SessionLimits(renewRetry = 2.seconds, renewRetryMax = 1.seconds) },
                { SessionLimits(verify = 0.seconds) },
                { SessionLimits(saveAttempts = 0) },
                { SessionLimits(revokeAttempts = 0, revokePauses = emptyList()) },
                { SessionLimits(revokePauses = listOf(1.seconds)) },
                { SessionLimits(revokePauses = listOf(1.seconds, (-1).seconds)) },
                { SessionLimits(revokeCall = 0.seconds) },
                { SessionLimits(revokeTotal = 0.seconds) },
            )
        wrong.forEach { assertThrows<IllegalArgumentException> { it() } }
        assertEquals(listOf(1.seconds, 2.seconds), SessionLimits().revokePauses)
        assertEquals(1.seconds, SessionLimits(renewRetry = 1.seconds, renewRetryMax = 1.seconds).renewRetryMax)
    }
}

private const val NOTICE_UNSEEN = "\"plan_notice_shown\":false"
private const val NOTICE_SEEN = "\"plan_notice_shown\":true"

private fun text(record: SessionRecord): String = record.encoded().toString(Charsets.UTF_8)

private fun Registration.copied(
    issuer: String = this.issuer,
    clientId: ClientId = this.clientId,
    subject: String = this.subject,
    createdAtMs: Long = this.createdAtMs,
): Registration = Registration(issuer, clientId, subject, email, emailVerified, nonce, authTime, createdAtMs)
