package dev.phoneagent.eval.harness

import dev.phoneagent.eval.mcp.Secret
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows

/** Nothing secret, and nothing shaped like a credential, goes into a run directory. */
class RedactionTest {
    private val key = "gw" + "-key/with\"quote"
    private val token = "tok" + "en_" + "A".repeat(TOKEN_PAD)
    private val redaction = Redaction(listOf(Secret(key), Secret(token)))

    @Test
    fun `each secret becomes its placeholder as written and escaped once or twice`() {
        val once = "gw-key/with\\\"quote"
        val twice = "gw-key/with\\\\\\\"quote"
        val text = "raw $key; in a line $once; in argsJson $twice; token $token"
        assertEquals(
            "raw {{secret:1}}; in a line {{secret:1}}; in argsJson {{secret:1}}; token {{secret:2}}",
            redaction.clean("harness.log", text),
        )
    }

    @Test
    fun `text shaped like a credential is refused, naming the file, the line and the shape only`() {
        val shapes =
            mapOf(
                "sk- key" to "the key is s" + "k-abcdefgh1234",
                "JWT" to "token=" + "ey" + "JhbGciOi.eyJzdWIi.c2lnbmF0",
                "Bearer token" to "Authorization: " + "Bear" + "er abcdefgh.1234",
            )
        for ((shape, line) in shapes) {
            val failure = assertThrows<HarnessException>(shape) { redaction.clean("run.json", "first\n$line\n") }
            assertEquals("run.json line 2 holds text shaped like a $shape; nothing written", failure.message)
        }
    }

    @Test
    fun `prose that only looks close is kept`() {
        val prose = "risk-assessment mask-sensitive " + "s" + "k-short bearer of news eyJ.only"
        assertEquals(prose, redaction.clean("summary.md", prose))
    }

    @Test
    fun `a placeholder is not a secret, and no secret is left`() {
        val cleaned = redaction.clean("a", "$key $token")
        assertFalse(key in cleaned || token in cleaned)
    }

    @Test
    fun `bytes hold a secret in any of its forms, and nothing else does`() {
        val once = "gw-key/with\\\"quote"
        for (form in listOf(key, once, token)) {
            assertTrue(redaction.holdsSecret(byteArrayOf(0, -1) + form.toByteArray() + byteArrayOf(-128)), form)
        }
        assertFalse(redaction.holdsSecret(byteArrayOf(0, -1) + key.dropLast(1).toByteArray()))
        assertFalse(Redaction(emptyList()).holdsSecret(key.toByteArray()))
    }

    @Test
    @Timeout(10)
    fun `long runs of a shape's chars are read in linear time`() {
        val long = "eyJ-".repeat(LONG) + " " + "eyJa.".repeat(LONG) + " " + "s" + "k".repeat(LONG)
        assertEquals(long, redaction.clean("long", long))
    }

    private companion object {
        const val TOKEN_PAD = 34
        const val LONG = 200_000
    }
}
