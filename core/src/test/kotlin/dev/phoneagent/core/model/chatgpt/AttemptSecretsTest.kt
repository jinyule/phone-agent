package dev.phoneagent.core.model.chatgpt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.SecureRandom

/** [AttemptSecrets] and [s256]: RFC 7636 vectors, freshness, shape, and nothing in `toString`. */
class AttemptSecretsTest {
    @Test
    fun `S256 matches RFC 7636 appendix B`() {
        assertEquals(RFC_CHALLENGE, s256(RFC_VERIFIER))
    }

    @Test
    fun `the verifier is the base64url of the drawn bytes and its challenge is S256`() {
        val random = ScriptedRandom(listOf(ByteArray(RANDOM_BYTES) { 1 }, ByteArray(RANDOM_BYTES) { 2 }, RFC_OCTETS))
        val secrets = AttemptSecrets.fresh(random)
        assertEquals(RFC_VERIFIER, secrets.verifier, "the third draw")
        assertEquals(RFC_CHALLENGE, secrets.challenge)
        assertEquals("AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE", secrets.state, "the first draw")
        assertEquals("AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI", secrets.nonce, "the second draw")
    }

    @Test
    fun `each value is 43 base64url characters without padding`() {
        val secrets = AttemptSecrets.fresh(SecureRandom())
        for (value in listOf(secrets.state, secrets.nonce, secrets.verifier, secrets.challenge)) {
            assertTrue(BASE64URL_43.matches(value), value)
        }
    }

    @Test
    fun `every attempt draws new values, and the three of one attempt differ`() {
        val random = SecureRandom()
        val first = AttemptSecrets.fresh(random)
        val second = AttemptSecrets.fresh(random)
        val all = listOf(first.state, first.nonce, first.verifier, second.state, second.nonce, second.verifier)
        assertEquals(all.size, all.toSet().size, "all six differ")
    }

    @Test
    fun `toString shows none of the values`() {
        val secrets = AttemptSecrets.fresh(SecureRandom())
        val text = secrets.toString()
        for (value in listOf(secrets.state, secrets.nonce, secrets.verifier, secrets.challenge)) {
            assertFalse(value in text)
        }
        assertEquals("AttemptSecrets(***)", text)
    }

    private companion object {
        const val RFC_VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        const val RFC_CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        val RFC_OCTETS =
            intArrayOf(
                116,
                24,
                223,
                180,
                151,
                153,
                224,
                37,
                79,
                250,
                96,
                125,
                216,
                173,
                187,
                186,
                22,
                212,
                37,
                77,
                105,
                214,
                191,
                240,
                91,
                88,
                5,
                88,
                83,
                132,
                141,
                121,
            ).map { it.toByte() }.toByteArray()
        val BASE64URL_43 = Regex("[A-Za-z0-9_-]{43}")
    }
}

/** A [SecureRandom] that hands out [draws] in order, one per `nextBytes`, each the size asked. */
internal class ScriptedRandom(
    draws: List<ByteArray>,
) : SecureRandom() {
    private val left = ArrayDeque(draws)

    override fun nextBytes(bytes: ByteArray) {
        val next = left.removeFirst()
        check(next.size == bytes.size) { "asked ${bytes.size} bytes, scripted ${next.size}" }
        next.copyInto(bytes)
    }
}
