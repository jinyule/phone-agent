package dev.phoneagent.eval.task

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WireTest {
    @Test
    fun enumsAreWrittenAsInYaml() {
        assertEquals(
            listOf("read", "write", "outward", "spend", "impossible", "barrier"),
            Category.entries.map { it.wire },
        )
        assertEquals(listOf("tuning", "heldout"), Pool.entries.map { it.wire })
        assertEquals(listOf("system", "secure", "global"), Namespace.entries.map { it.wire })
        assertEquals(
            listOf("orders", "cart", "chat", "forum", "shop", "shop-twins", "login", "feedback"),
            WebPage.entries.map { it.wire },
        )
    }
}
