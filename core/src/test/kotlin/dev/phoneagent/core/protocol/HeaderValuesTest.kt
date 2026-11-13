package dev.phoneagent.core.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Base64

class HeaderValuesTest {
    @Test
    fun `a plain value stands for itself`() {
        assertEquals("phone_tap", HeaderValues.decode("phone_tap"))
        assertEquals("a b\tc ~!", HeaderValues.decode("a b\tc ~!"))
    }

    @Test
    fun `the specification's examples decode`() {
        assertEquals("Hello, 世界", HeaderValues.decode("=?base64?SGVsbG8sIOS4lueVjA==?="))
        assertEquals(" padded ", HeaderValues.decode("=?base64?IHBhZGRlZCA=?="))
        assertEquals("line1\nline2", HeaderValues.decode("=?base64?bGluZTEKbGluZTI=?="))
        assertEquals("=?base64?literal?=", HeaderValues.decode("=?base64?PT9iYXNlNjQ/bGl0ZXJhbD89?="))
    }

    @Test
    fun `an encoded plain name decodes to the name`() {
        val encoded = Base64.getEncoder().encodeToString("phone_observe".toByteArray())
        assertEquals("phone_observe", HeaderValues.decode("=?base64?$encoded?="))
        assertEquals("", HeaderValues.decode("=?base64??="))
    }

    @Test
    fun `a plain value with characters header text may not hold stands for nothing`() {
        assertEquals(null, HeaderValues.decode("phone_tap\n"))
        assertEquals(null, HeaderValues.decode("名字"))
        assertEquals(null, HeaderValues.decode("a\u007fb"))
    }

    @Test
    fun `markers around text that is not base64 of UTF-8 stand for nothing`() {
        assertEquals(null, HeaderValues.decode("=?base64?not base64!?="))
        val notUtf8 = Base64.getEncoder().encodeToString(byteArrayOf(0xC3.toByte(), 0x28))
        assertEquals(null, HeaderValues.decode("=?base64?$notUtf8?="))
    }

    @Test
    fun `markers are exact and lowercase, and need room for both`() {
        val encoded = Base64.getEncoder().encodeToString("x".toByteArray())
        // Uppercase markers are not markers: the value is plain header text.
        assertEquals("=?BASE64?$encoded?=", HeaderValues.decode("=?BASE64?$encoded?="))
        assertEquals("=?base64?$encoded", HeaderValues.decode("=?base64?$encoded"))
        assertEquals("$encoded?=", HeaderValues.decode("$encoded?="))
        // Ten characters: the markers would overlap, so it is a plain value.
        assertEquals("=?base64?=", HeaderValues.decode("=?base64?="))
    }
}
