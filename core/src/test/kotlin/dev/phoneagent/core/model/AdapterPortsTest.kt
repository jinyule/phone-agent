package dev.phoneagent.core.model

import dev.phoneagent.core.ids.BlobRef
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class AdapterPortsTest {
    @Test
    fun `a credential resolver renews only the value a 401 refused and has no secret for None`() =
        runTest {
            var current = SecretValue("token-0")
            var renewed = 0
            val resolver =
                object : CredentialResolver {
                    override suspend fun secret(
                        credential: Credential,
                        rejected: SecretValue?,
                    ): SecretValue? =
                        when (credential) {
                            Credential.None -> {
                                null
                            }

                            is Credential.ApiKey -> {
                                SecretValue("sk-test-not-a-real-key")
                            }

                            is Credential.ChatGptPlan -> {
                                if (rejected == current) current = SecretValue("token-${++renewed}")
                                current
                            }
                        }

                    override suspend fun refused(
                        credential: Credential,
                        value: SecretValue,
                    ) = Unit
                }
            val plan = Credential.ChatGptPlan(SecretRef("chatgpt"))
            assertEquals(null, resolver.secret(Credential.None, rejected = null))
            assertEquals(
                SecretValue("sk-test-not-a-real-key"),
                resolver.secret(Credential.ApiKey(SecretRef("k")), null),
            )
            assertEquals(SecretValue("token-0"), resolver.secret(plan, rejected = null))
            assertEquals(SecretValue("token-1"), resolver.secret(plan, rejected = SecretValue("token-0")))
            // A second request refused with the old value gets the renewed one, not another renewal.
            assertEquals(SecretValue("token-1"), resolver.secret(plan, rejected = SecretValue("token-0")))
            assertEquals(1, renewed)
        }

    @Test
    fun `a secret value never prints itself`() {
        val secret = SecretValue("sk-test-not-a-real-key")
        assertEquals("SecretValue(***)", secret.toString())
        assertFalse("not-a-real" in "$secret" + listOf(secret) + Pair(secret, 1))
        assertEquals("sk-test-not-a-real-key", secret.value)
    }

    @Test
    fun `a secret value has no serializer`() {
        assertThrows<SerializationException> { serializer<SecretValue>() }
        assertThrows<SerializationException> { Json.encodeToString(SecretValue("sk-test-not-a-real-key")) }
    }

    @Test
    fun `a blob source returns the bytes or throws IOException`() =
        runTest {
            val present = BlobRef("a".repeat(64))
            val source =
                BlobSource { ref ->
                    if (ref == present) byteArrayOf(1, 2) else throw IOException("missing blob $ref")
                }
            assertArrayEquals(byteArrayOf(1, 2), source.bytes(present))
            assertThrows<IOException> { source.bytes(BlobRef("b".repeat(64))) }
        }
}
