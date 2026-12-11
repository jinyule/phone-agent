package dev.phoneagent.eval.harness

import dev.phoneagent.core.protocol.http.TokenDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.SecureRandom

/** The batch's pairing token: the phone's own format, and only its digest leaves the harness. */
class McpTokenTest {
    @Test
    fun `a token is the phone's format, and its digest is what the phone verifies it by`() {
        val token = McpToken.create()
        val text = token.secret.reveal()
        assertTrue(TokenDigest.wellFormed(text), text)
        assertTrue(Regex("[0-9a-f]{64}").matches(token.digest), token.digest)
        val bytes = token.digest.chunked(2).map { it.toInt(16).toByte() }
        val phone = TokenDigest(bytes.toByteArray())
        assertTrue(phone.verify(text))
        assertEquals("***", token.secret.toString())
        assertNotEquals(text, McpToken.create().secret.reveal())
    }

    @Test
    fun `the bytes come from the random given, all 32 of them`() {
        val fixed =
            object : SecureRandom() {
                override fun nextBytes(bytes: ByteArray) = bytes.indices.forEach { bytes[it] = (it + 1).toByte() }
            }
        val text = McpToken.create(fixed).secret.reveal()
        assertEquals("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA", text)
    }
}
