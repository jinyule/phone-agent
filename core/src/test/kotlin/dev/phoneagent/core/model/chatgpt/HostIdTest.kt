package dev.phoneagent.core.model.chatgpt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.security.SecureRandom

/** [HostId]: the generated form, and which saved values load. */
class HostIdTest {
    @Test
    fun `a generated id is urn uuid with version 4 and the RFC variant`() {
        assertEquals(
            "urn:uuid:00000000-0000-4000-8000-000000000000",
            HostId.generate(ScriptedRandom(listOf(ByteArray(16)))).value,
        )
        assertEquals(
            "urn:uuid:ffffffff-ffff-4fff-bfff-ffffffffffff",
            HostId.generate(ScriptedRandom(listOf(ByteArray(16) { -1 }))).value,
        )
        val bytes = ByteArray(16) { (it * 17).toByte() }
        assertEquals(
            "urn:uuid:00112233-4455-4677-8899-aabbccddeeff",
            HostId.generate(ScriptedRandom(listOf(bytes))).value,
        )
    }

    @Test
    fun `generated ids differ and load back`() {
        val random = SecureRandom()
        val ids = List(4) { HostId.generate(random) }
        assertEquals(4, ids.toSet().size)
        ids.forEach { assertEquals(it, HostId.parse(it.value)) }
        assertEquals(ids[0].value, ids[0].toString())
        val boxed: Any = ids[0]
        assertEquals(ids[0].value, boxed.javaClass.getMethod("getValue").invoke(boxed), "the getter Java callers use")
    }

    @Test
    fun `the three documented forms load`() {
        for (text in listOf(
            "urn:uuid:3f2504e0-4f89-41d3-9a0c-0305e82c3301",
            "urn:ietf:params:oauth:jwk-thumbprint:sha-256:NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs",
            "did:key:z6Mk" + "1".repeat(40),
        )) {
            assertEquals(text, HostId.parse(text)?.value, text)
        }
    }

    @Test
    fun `anything else does not load`() {
        for (text in listOf(
            "",
            "did:web:example.com",
            "did:key:6Mk" + "1".repeat(40),
            "did:key:z0OIl",
            "urn:uuid:3F2504E0-4F89-41D3-9A0C-0305E82C3301",
            "urn:uuid:3f2504e0-4f89-41d3-9a0c-0305e82c330",
            "urn:uuid:3f2504e0-4f89-41d3-9a0c-0305e82c3301\n",
            " urn:uuid:3f2504e0-4f89-41d3-9a0c-0305e82c3301",
            "3f2504e0-4f89-41d3-9a0c-0305e82c3301",
            "urn:ietf:params:oauth:jwk-thumbprint:sha-256:",
            "urn:ietf:params:oauth:jwk-thumbprint:NzbLsXh8uDCcd",
            "urn:ietf:params:oauth:jwk-thumbprint:sha-256:Nzb+Lsh/8u=",
            "user@example.com",
        )) {
            assertNull(HostId.parse(text), text)
        }
    }

    @Test
    fun `an id may be 255 characters long, not 256`() {
        val prefix = "urn:ietf:params:oauth:jwk-thumbprint:sha-256:"
        val longest = prefix + "a".repeat(HostId.MAX_LENGTH - prefix.length)
        assertEquals(longest, HostId.parse(longest)?.value)
        assertNull(HostId.parse(longest + "a"))
    }
}
