package dev.phoneagent.eval.judge

import dev.phoneagent.eval.evidence.RunEvidence

// Rejected: the phone's facts built from the agent's log, so mode A would read the PC's verdicts.
internal fun facts(evidence: RunEvidence) = PhoneFacts(evidence.agentLog)
