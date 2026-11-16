package dev.phoneagent.eval.metrics

import dev.phoneagent.eval.evidence.AgentLog

// Rejected: a reference to a log type's constructor wraps records as well as a call does.
internal val wrap = ::AgentLog
