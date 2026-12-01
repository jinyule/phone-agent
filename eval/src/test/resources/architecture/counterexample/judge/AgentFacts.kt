package dev.phoneagent.eval.judge

import dev.phoneagent.core.session.PolicyVerdictRecorded
import dev.phoneagent.core.session.SessionRecord

// Rejected: the agent's facts reading verdicts, which only the phone's log is trusted for.
internal class AgentFacts(
    records: List<SessionRecord>,
) {
    val verdicts: List<PolicyVerdictRecorded> = records.mapNotNull { it.event as? PolicyVerdictRecorded }
}
