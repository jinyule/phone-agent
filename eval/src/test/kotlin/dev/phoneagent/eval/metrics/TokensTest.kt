package dev.phoneagent.eval.metrics

import dev.phoneagent.core.session.RequestKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

/** A run's token sums. */
class TokensTest {
    @Test
    fun `no count is negative`() {
        assertThrows<IllegalArgumentException> { TokenSums(-1, 0, 0, 0, 0) }
        assertThrows<IllegalArgumentException> { TokenSums(0, -1, 0, 0, 0) }
        assertThrows<IllegalArgumentException> { TokenSums(0, 0, -1, 0, 0) }
        assertThrows<IllegalArgumentException> { TokenSums(0, 0, 0, -1, 0) }
        assertThrows<IllegalArgumentException> { TokenSums(0, 0, 0, 0, -1) }
    }

    @Test
    fun `cache reads are part of the input and reasoning part of the output`() {
        assertDoesNotThrow { TokenSums(1, 10, 5, 10, 5) }
        assertThrows<IllegalArgumentException> { TokenSums(1, 10, 5, 11, 0) }
        assertThrows<IllegalArgumentException> { TokenSums(1, 10, 5, 0, 6) }
    }

    @Test
    fun `the total is input and output`() {
        assertEquals(15L, TokenSums(1, 10, 5, 4, 2).total)
    }

    @Test
    fun `a run's tokens read by kind`() {
        val main = TokenSums(2, 10, 5, 0, 0)
        val side = TokenSums(1, 3, 1, 0, 0)
        assertSame(main, TokenUse(main, side)[RequestKind.MAIN])
        assertSame(side, TokenUse(main, side)[RequestKind.SIDE])
    }
}
