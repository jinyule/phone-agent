package dev.phoneagent.core.model.chatgpt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [encoded] and [decodedRecord]: every state round-trips, and only what this version wrote is read back. */
class SessionRecordTest {
    private val records =
        listOf(
            signedIn(1),
            SessionRecord.Refreshing(TEST_REGISTRATION, testTokens(2)),
            SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.EXPIRED),
            SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.UNCERTAIN),
            SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-3"),
            SessionRecord.SigningOut(TEST_REGISTRATION, revocable = null),
            SessionRecord.SignedOut(TEST_REGISTRATION, revoked = true),
            SessionRecord.SignedOut(TEST_REGISTRATION, revoked = false),
            SessionRecord.SignedOut(registration("user-test-1", null, planNoticeShown = true), revoked = false),
        )

    private fun registration(
        subject: String,
        email: String?,
        planNoticeShown: Boolean = false,
    ) = Registration(
        "https://auth.example.test",
        TEST_CLIENT,
        subject,
        email,
        false,
        "nonce-test-1",
        null,
        NOW_MS,
        planNoticeShown,
    )

    private fun text(record: SessionRecord) = record.encoded().toString(Charsets.UTF_8)

    private fun read(text: String) = decodedRecord(text.toByteArray(Charsets.UTF_8))

    /** Everything a record holds, as one comparable string. */
    private fun SessionRecord.described(): String {
        val r = registration
        val head = listOf(javaClass.simpleName, r.issuer, r.clientId, r.subject, r.email, r.emailVerified, r.nonce)
        val times = listOf(r.authTime, r.createdAtMs, r.planNoticeShown)
        val tail =
            when (this) {
                is SessionRecord.SignedIn -> tokens.described()
                is SessionRecord.Refreshing -> tokens.described()
                is SessionRecord.NeedsSignIn -> "$reason"
                is SessionRecord.SigningOut -> "$revocable"
                is SessionRecord.SignedOut -> "$revoked"
            }
        return "$head $times | $tail"
    }

    private fun TokenSet.described() = "$accessToken $refreshToken $idToken $expiresAtMs $issuedAtMs ${scopes.sorted()}"

    @Test
    fun `every state reads back as it was written`() {
        for (record in records) {
            assertEquals(record.described(), read(text(record))?.described(), record.toString())
        }
        val bare =
            SessionRecord.SignedIn(
                registration(subject = "user-test-1", email = null),
                TokenSet("test-access-4", "test-refresh-4", null, NOW_MS + 1, NOW_MS, emptySet()),
            )
        assertEquals(bare.described(), read(text(bare))?.described())
    }

    @Test
    fun `every member is written, nulls too, in a versioned format`() {
        val written = text(SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.EXPIRED))
        assertTrue(written.startsWith("{\"version\":1,\"state\":\"needs_sign_in\","), written)
        for (name in listOf("tokens", "revocable", "revoked")) assertTrue("\"$name\":null" in written, name)
        assertTrue("\"reason\":\"EXPIRED\"" in written, written)
    }

    @Test
    fun `toString shows the state and the client, never a token`() {
        for (record in records) {
            val shown = record.toString()
            assertTrue(shown.startsWith(record.javaClass.simpleName + "("), shown)
            assertTrue(TEST_CLIENT.value in shown, shown)
            assertFalse("test-" in shown.replace(TEST_CLIENT.value, ""), shown)
            assertFalse(TEST_REGISTRATION.subject in shown || checkNotNull(TEST_REGISTRATION.email) in shown, shown)
        }
        assertEquals("TokenSet(***)", testTokens(1).toString())
    }

    @Test
    fun `a text this version did not write is no record`() {
        val good = text(signedIn(1))
        val client = "\"client_id\":\"${TEST_CLIENT.value}\""
        val texts =
            listOf(
                "",
                "{}",
                "[]",
                good.replace("\"version\":1", "\"version\":2"),
                good.replace("\"version\":1", "\"version\":\"1\""),
                good.replace("\"version\":1,", ""),
                good.replace("\"state\":\"signed_in\"", "\"state\":\"active\""),
                good.replace("\"state\":\"signed_in\"", "\"state\":null"),
                good.replace("{\"version\"", "{\"extra\":1,\"version\""),
                good.replace(client, "\"client_id\":\"${ChatGptEndpoints.DYNAMIC_CLIENT}\""),
                good.replace(client, "\"client_id\":\"a b\""),
                good.replace("\"subject\":\"user-test-1\"", "\"subject\":\"\""),
                good.replace("\"subject\":\"user-test-1\"", "\"subject\":\"${"s".repeat(MAX_SUBJECT + 1)}\""),
                good.replace("\"email_verified\":true", "\"email_verified\":\"true\""),
                good.replace("\"version\":1", "\"version\":1e0"),
                good.replace("\"subject\":\"user-test-1\"", "\"subject\":1"),
                good.replace("\"subject\":\"user-test-1\"", "\"subject\":[]"),
                good.replace("\"subject\":\"user-test-1\"", "\"subject\":{}"),
                good.replace(Regex("\"scopes\":\\[[^\\]]*]"), "\"scopes\":\"openid\""),
                good.replace("\"scopes\":[", "\"scopes\":[1,"),
                good.replace("\"tokens\":{", "\"tokens\":{\"extra\":1,"),
                good.replace("\"refresh\":\"test-refresh-1\",", ""),
                good + " x",
                good.replace("{\"version\"", "{\"version\":1,\"version\""),
            )
        val read = texts.filter { read(it) != null }
        assertEquals(emptyList<String>(), read)
        assertNull(decodedRecord(byteArrayOf(0xC3.toByte(), 0x28)))
    }

    @Test
    fun `the subject may be as long as an ID token's`() {
        val long = registration(subject = "s".repeat(MAX_SUBJECT), email = null)
        assertEquals(MAX_SUBJECT, read(text(SessionRecord.SignedOut(long, true)))?.registration?.subject?.length)
    }

    @Test
    fun `a state without what it needs is no record`() {
        val signedIn = text(signedIn(1))
        val needs = text(SessionRecord.NeedsSignIn(TEST_REGISTRATION, SignInReason.EXPIRED))
        val signedOut = text(SessionRecord.SignedOut(TEST_REGISTRATION, revoked = true))
        val tokens = signedIn.substring(signedIn.indexOf("\"tokens\":{"), signedIn.indexOf("},") + 1)
        val texts =
            listOf(
                signedIn.replace(tokens, "\"tokens\":null"),
                signedIn.replace(tokens, "\"tokens\":null").replace("\"signed_in\"", "\"refreshing\""),
                needs.replace("\"reason\":\"EXPIRED\"", "\"reason\":null"),
                needs.replace("\"reason\":\"EXPIRED\"", "\"reason\":\"LATER\""),
                signedOut.replace("\"revoked\":true", "\"revoked\":null"),
            )
        assertEquals(emptyList<String>(), texts.filter { read(it) != null })
    }

    @Test
    fun `tokens must expire after they were issued`() {
        val issued = NOW_MS - 1000
        val at = { expires: Long ->
            text(SessionRecord.SignedIn(TEST_REGISTRATION, TokenSet("a", "r", null, expires, issued, PLAN_SCOPES)))
        }
        assertNull(read(at(issued)))
        assertNull(read(at(issued - 1)))
        assertEquals(issued + 1, (read(at(issued + 1)) as? SessionRecord.SignedIn)?.tokens?.expiresAtMs)
    }

    @Test
    fun `tokens read back must have the shapes a token response gives them`() {
        fun record(
            access: String = "a",
            refresh: String = "r",
            id: String? = "i",
            scopes: Set<String> = PLAN_SCOPES,
        ) = SessionRecord.SignedIn(TEST_REGISTRATION, TokenSet(access, refresh, id, NOW_MS + 1, NOW_MS, scopes))
        val longest = "t".repeat(MAX_TOKEN_LENGTH)
        val held =
            listOf(
                record(),
                record(access = longest, refresh = longest, id = longest),
                record(access = "!~\"\\", refresh = "!~\"\\", id = "!~\"\\"),
                record(id = null),
                record(scopes = setOf("!~#")),
            )
        assertEquals(emptyList<SessionRecord>(), held.filter { decodedRecord(it.encoded())?.let(::text) != text(it) })
        val misshapen =
            mapOf(
                "empty access" to record(access = ""),
                "empty refresh" to record(refresh = ""),
                "empty id" to record(id = ""),
                "blank in access" to record(access = "a b"),
                "blank in refresh" to record(refresh = "r b"),
                "blank in id" to record(id = "i b"),
                "non-ASCII access" to record(access = "é"),
                "control in refresh" to record(refresh = "r" + Char(1)),
                "long access" to record(access = longest + "t"),
                "long refresh" to record(refresh = longest + "t"),
                "long id" to record(id = longest + "t"),
                "empty scope" to record(scopes = PLAN_SCOPES + ""),
                "blank in scope" to record(scopes = PLAN_SCOPES + "a b"),
                "quote in scope" to record(scopes = PLAN_SCOPES + "a\""),
                "backslash in scope" to record(scopes = PLAN_SCOPES + "a\\"),
            )
        val taken = misshapen.filter { (_, written) -> decodedRecord(written.encoded()) != null }
        assertEquals(emptyList<String>(), taken.keys.toList())
        val refreshing = SessionRecord.Refreshing(TEST_REGISTRATION, record(access = "").tokens)
        assertNull(decodedRecord(refreshing.encoded()), "a marker with misshapen tokens")
    }

    @Test
    fun `a sign-out record's token to revoke must have the shape a token response gives it`() {
        val longest = "t".repeat(MAX_TOKEN_LENGTH)
        val held = listOf(longest, "!~\"\\", null).map { SessionRecord.SigningOut(TEST_REGISTRATION, it) }
        assertEquals(emptyList<SessionRecord>(), held.filter { decodedRecord(it.encoded())?.let(::text) != text(it) })
        val misshapen =
            mapOf(
                "empty" to "",
                "blank" to "test-refresh 3",
                "non-ASCII" to "test-é",
                "control" to "test-refresh" + Char(1),
                "long" to longest + "t",
            )
        val taken =
            misshapen.filter { (_, revocable) ->
                decodedRecord(SessionRecord.SigningOut(TEST_REGISTRATION, revocable).encoded()) != null
            }
        assertEquals(emptyList<String>(), taken.keys.toList())
        val written = text(SessionRecord.SigningOut(TEST_REGISTRATION, "test-refresh-3"))
        assertNull(read(written.replace("test-refresh-3", "test refresh 3")), "edited on disk")
    }

    @Test
    fun `members a state does not use are not read`() {
        val signedOut = text(SessionRecord.SignedOut(TEST_REGISTRATION, revoked = true))
        val withReason = signedOut.replace("\"reason\":null", "\"reason\":\"EXPIRED\"")
        assertTrue((read(withReason) as? SessionRecord.SignedOut)?.revoked == true)
        assertTrue(testTokens(1).plan)
        assertFalse(testTokens(1, scopes = setOf("openid")).plan)
    }
}
