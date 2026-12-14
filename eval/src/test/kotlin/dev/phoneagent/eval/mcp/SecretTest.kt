package dev.phoneagent.eval.mcp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SecretTest {
    @Test
    fun `a secret prints as stars, in a template too, and only reveal gives its text`() {
        val secret = Secret("s3cr3t-value")
        assertEquals("***", secret.toString())
        assertEquals("key=***", "key=$secret")
        assertEquals("[***]", listOf(secret).toString())
        assertEquals("s3cr3t-value", secret.reveal())
    }

    @Test
    fun `a blank secret is a configuration error`() {
        assertThrows<IllegalArgumentException> { Secret(" ") }
    }
}
