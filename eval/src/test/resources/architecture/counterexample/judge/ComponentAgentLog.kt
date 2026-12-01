package dev.phoneagent.eval.judge

import dev.phoneagent.eval.evidence.RunEvidence

// Rejected: componentN reads a field of the evidence without naming it (Codex S1).
internal fun facts(evidence: RunEvidence) = PhoneFacts(evidence.component3())
