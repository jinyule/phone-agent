package dev.phoneagent.core.policy.rules

import dev.phoneagent.core.testing.Golden
import org.junit.jupiter.api.Test

/** The model-visible refusal hints (policy-rules.md §6.2), kept as a golden file (AGENTS.md §5). */
class RefusalHintsGoldenTest {
    @Test
    fun `every refusal hint`() {
        val lines = Refusal.entries.map { "${it.reason}: ${it.verdict().hintForModel}" }
        Golden.assertMatches("policy/refusal-hints.expected.txt", lines.joinToString("\n"))
    }
}
