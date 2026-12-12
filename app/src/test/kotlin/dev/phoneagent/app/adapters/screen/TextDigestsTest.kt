package dev.phoneagent.app.adapters.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** [TextDigests] is HMAC-SHA256 cut to 128 bits, under its own key. */
class TextDigestsTest {
    @Test
    fun aDigestIsTheFirst128BitsOfHmacSha256InLowercaseHex() {
        // RFC 4231, test case 2.
        val digests = TextDigests("Jefe".toByteArray(Charsets.US_ASCII))
        assertEquals("5bdcc146bf60754e6a042426089575c7", digests.of("what do ya want for nothing?"))
    }

    @Test
    fun equalTextsDigestAlikeUnderOneKeyAndDifferentlyUnderAnother() {
        val one = TextDigests.random()
        val text = "测试草稿".repeat(130)
        assertEquals(one.of(text), one.of(String(text.toCharArray())))
        assertNotEquals(one.of(text), one.of(text + "。"))
        assertNotEquals(one.of(text), TextDigests.random().of(text))
    }

    @Test
    fun theKeyIsCopiedAndNotPrinted() {
        val key = ByteArray(32) { it.toByte() }
        val digests = TextDigests(key)
        val before = digests.of("测试")
        key.fill(0)
        assertEquals(before, digests.of("测试"))
        assertFalse(digests.toString().contains("0102"))
        assertEquals("TextDigests", digests.toString())
    }
}
