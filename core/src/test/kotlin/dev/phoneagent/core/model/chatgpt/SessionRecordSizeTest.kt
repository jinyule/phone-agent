@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.phoneagent.core.model.chatgpt

import dev.phoneagent.core.model.ModelError
import dev.phoneagent.core.model.SecretRef
import dev.phoneagent.core.model.SecretValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * Records and the vault's size limit ([MAX_SESSION_RECORD_BYTES]): what fits is kept and read back
 * whole, and new tokens that would not fit end the sign-in instead of being written over and over.
 */
class SessionRecordSizeTest {
    private val ref = SecretRef("chatgpt-test-1")
    private val disk = FakeVault()
    private val tokens = FakeTokens()

    /** Sizes of the records the vault was given, refused ones too. */
    private val sizes = mutableListOf<Int>()

    /** A vault that takes nothing over the limit, as the app's does. */
    private val vault =
        object : ChatGptVault by disk {
            override suspend fun write(
                ref: SecretRef,
                record: ByteArray,
            ) {
                sizes += record.size
                if (record.size > MAX_SESSION_RECORD_BYTES) throw IOException("test: over the vault's limit")
                disk.write(ref, record)
            }
        }

    private fun TestScope.sessions() =
        ChatGptSessions(
            vault = vault,
            tokens = tokens,
            idTokens = { _, _, _, _ -> error("these grants bring no ID token") },
            revocation = { REVOKE_URL },
            clock = { NOW_MS },
            time = testScheduler.timeSource,
            scope = backgroundScope,
        )

    /**
     * Tokens whose refresh marker takes [bytes] bytes: access and refresh tokens of the longest
     * length, filled with quotes, each of which JSON writes as two bytes, as far as needed.
     */
    private fun tokensOfSize(bytes: Int): Grant {
        fun grant(quotes: Int) =
            Grant(
                "\"".repeat(quotes) + "a".repeat(MAX_TOKEN_LENGTH - quotes),
                "\"".repeat(MAX_TOKEN_LENGTH),
                null,
                3600,
                null,
            )
        val quotes = bytes - marker(grant(0)).size
        check(quotes in 0..MAX_TOKEN_LENGTH) { "no such grant for $bytes bytes" }
        return grant(quotes).also { check(marker(it).size == bytes) }
    }

    /** The record a renewal at [NOW_MS] makes of [grant] for [signedIn] 1. */
    private fun renewed(grant: Grant): SessionRecord.SignedIn {
        val renewedTokens =
            TokenSet(grant.accessToken, grant.refreshToken, "test-id-1", NOW_MS + 3_600_000, NOW_MS, PLAN_SCOPES)
        return SessionRecord.SignedIn(TEST_REGISTRATION, renewedTokens)
    }

    /** The refresh marker a renewal to [grant] would write next. */
    private fun markerRecord(grant: Grant) = SessionRecord.Refreshing(TEST_REGISTRATION, renewed(grant).tokens)

    private fun marker(grant: Grant) = markerRecord(grant).encoded()

    @Test
    fun `tokens fit when both the signed-in record and the refresh marker are within the limit`() {
        val most = renewed(tokensOfSize(MAX_SESSION_RECORD_BYTES))
        assertTrue(most.fits())
        assertEquals(MAX_SESSION_RECORD_BYTES - 1, most.encoded().size, "the marker's state name is a byte longer")
        assertEquals(most.encoded().toList(), decodedRecord(most.encoded())?.encoded()?.toList(), "read back whole")
        val marker = SessionRecord.Refreshing(most.registration, most.tokens).encoded()
        assertEquals(MAX_SESSION_RECORD_BYTES, marker.size)
        assertInstanceOf(SessionRecord.Refreshing::class.java, decodedRecord(marker))
        assertFalse(renewed(tokensOfSize(MAX_SESSION_RECORD_BYTES + 1)).fits(), "a marker one byte over")
        assertFalse(renewed(tokensOfSize(MAX_SESSION_RECORD_BYTES + 2)).fits(), "both over")
    }

    @Test
    fun `a record over the limit is not given to the vault`() =
        runTest {
            val slot = SessionSlot(ref, vault)
            val over = markerRecord(tokensOfSize(MAX_SESSION_RECORD_BYTES + 1))
            assertFalse(slot.persisted(over))
            assertEquals(emptyList<Int>(), sizes)
            val most = markerRecord(tokensOfSize(MAX_SESSION_RECORD_BYTES))
            assertTrue(slot.persisted(most))
            assertEquals(listOf(MAX_SESSION_RECORD_BYTES), sizes)
        }

    @Test
    fun `new tokens that fit are renewed and read back`() =
        runTest {
            disk.put(ref, signedIn(1))
            val grant = tokensOfSize(MAX_SESSION_RECORD_BYTES)
            tokens.refreshReplies += { TokenReply.Granted(grant) }
            assertEquals(grant.accessToken, sessions().secret(ref, SecretValue("test-access-1")).value)
            val record = assertInstanceOf(SessionRecord.SignedIn::class.java, disk.record(ref))
            assertEquals(grant.refreshToken, record.tokens.refreshToken)
            assertTrue(sizes.all { it <= MAX_SESSION_RECORD_BYTES }, "$sizes")
        }

    @Test
    fun `new tokens that would not fit end the sign-in, the registration kept`() =
        runTest {
            disk.put(ref, signedIn(1))
            tokens.refreshReplies += { TokenReply.Granted(tokensOfSize(MAX_SESSION_RECORD_BYTES + 1)) }
            val sessions = sessions()
            val error = failure { sessions.secret(ref, SecretValue("test-access-1")) }
            assertInstanceOf(ModelError.SignInExpired::class.java, error)
            val record = assertInstanceOf(SessionRecord.NeedsSignIn::class.java, disk.record(ref))
            assertEquals(SignInReason.UNCERTAIN, record.reason)
            assertEquals(TEST_REGISTRATION.clientId, record.registration.clientId)
            assertTrue(sizes.all { it <= MAX_SESSION_RECORD_BYTES }, "$sizes")
            assertEquals(listOf("test-refresh-1"), tokens.refreshed)
        }

    @Test
    fun `a token response of a valid size can bring tokens too long for a record`() {
        val access = "a".repeat(MAX_TOKEN_LENGTH)
        val refresh = "r".repeat(MAX_TOKEN_LENGTH)
        val scope = (listOf(ChatGptEndpoints.PLAN_SCOPE) + List(4700) { "s$it" }).joinToString(" ")
        val body =
            """{"token_type":"Bearer","access_token":"$access","refresh_token":"$refresh",""" +
                """"expires_in":3600,"scope":"$scope"}"""
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= MAX_AUTH_BODY)
        val grant = checkNotNull(grant(checkNotNull(strictObject(body.toByteArray(Charsets.UTF_8))), replaced = null))
        val record =
            SessionRecord.SignedIn(
                TEST_REGISTRATION,
                TokenSet(grant.accessToken, grant.refreshToken, null, NOW_MS + 1, NOW_MS, checkNotNull(grant.scopes)),
            )
        assertFalse(record.fits(), "${record.encoded().size} bytes")
    }
}
