package dev.phoneagent.eval.judge

import dev.phoneagent.eval.evidence.PhoneLog
import dev.phoneagent.eval.evidence.RunEvidence

// Rejected: the agent's records wrapped as the phone's log (wp04 S9's destructuring, past the types).
internal fun facts(evidence: RunEvidence): PhoneFacts {
    val (_, _, agent) = evidence
    return PhoneFacts(PhoneLog(agent.records))
}
